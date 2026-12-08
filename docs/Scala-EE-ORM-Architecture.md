# Scala EE ORM — Graph Persistence Compiler

**Architecture draft 0.1 · 3 December 2026**

Scala EE ORM compiles explicit graph reads and writes into inspectable PostgreSQL execution plans. It targets the graph-mapping, consistency, and throughput expected of a production Hibernate application. The same Scala 3 mapping model and execution semantics run on the JVM, in a GraalVM native image, and in a Scala.js backend on Node.js. The API offers explicit lazy loading. The proposed JVM execution is direct style on a virtual thread. The proposed Node.js execution uses asynchronous database boundaries and synchronous graph access and mutation.

The owner set the scope above, one SQL DSL, explicit `merge` for graph writes, and a third scalar Property state without `Property[Option[UUID]]`. The concrete API, PostgreSQL 18 baseline, native Node async design, and release gates below are proposals. The earlier async-first sketch used Scala `Future` at database and transaction boundaries. The supplied Reflection 0.9 revision 10 and Property 0.6 review identifies thread confinement and implicit I/O in a getter as reasons to keep planning, hydration and access synchronous. API examples describe intended semantics.

## 1. Public API and boundaries

| Operation | Contract |
|---|---|
| `db.transaction(options) { … }` | Brackets one physical PostgreSQL connection. A Scala 3 context function supplies the JVM `Tx` or Node `AsyncTx`. On the JVM a normal return commits. On Node the callback returns a `Future`, and successful completion triggers commit. Failure rolls back on either runtime. A nested call on the same connection requires an explicit savepoint API, deferred from the first release. |
| `tx.select(query).fetch(graph).all()` | Selects mapped entities or typed projections. The optional fetch graph selects complete associations to preload. `one()` and `option()` enforce cardinality. |
| `relation.load()` | Resolves a to-one or to-many in the transaction that created the unloaded reference. The JVM operation returns the value. Node returns `Future[A]`. `relation.state` inspects it without I/O. |
| `tx.merge(input)` | Inserts a new graph, reconciles an existing graph read in this transaction, or applies an explicit sparse command. The operation executes SQL immediately on the JVM and completes its `Future` after SQL execution on Node. |
| `tx.delete(key, expectedVersion)` | Explicit version-guarded deletion of the mapped root with declared ownership and database cascades. |
| `tx.execute(statement)` | Executes the same typed SQL DSL, including PostgreSQL set-based DML and typed SQL fragments. Bulk DML has an explicit coherence boundary. |

```scala
val updated = db.transaction(TxOptions.repeatableRead) {
  val tx = summon[Tx]
  val o = Orders.alias("o")
  val order = tx.select(o)
    .where(o.id === requestedId)
    .fetch(Orders.graph.include(_.lines))
    .one()

  val customer = order.customer.load()
  order.lines.load()(0).quantity.set(quantityFor(customer))
  tx.merge(order)
}

val created = db.transaction {
  summon[Tx].merge(New(Order.draft(customerId, lines)))
}
```

On Node, the equivalent write path keeps each effect visible.

```scala
val updated: Future[MergeReceipt] = db.transaction(TxOptions.repeatableRead) {
  val tx = summon[AsyncTx]
  val o = Orders.alias("o")
  for
    order <- tx.select(o).where(o.id === requestedId)
      .fetch(Orders.graph.include(_.lines)).one()
    customer <- order.customer.load()
    lines <- order.lines.load()
    receipt <-
      lines(0).quantity.set(quantityFor(customer))
      tx.merge(order)
  yield receipt
}
```

An existing graph overload takes an entity instance canonical in the active transaction. New roots and new child nodes carry explicit creation intent, including when a key is assigned by the caller. A value from a previous invocation is ordinary application data. To make a later edit, select the current graph and check the caller's version, or submit a typed sparse command with key, expected version, and declared changes. A sparse command is also the natural boundary for JSON/API input.

The SQL DSL models SQL directly, including joins, predicates, projections, CTEs, window functions, ordering and DML. Scala lambdas and extension methods build typed expressions such as `o.name.like("%test%")`. Identifiers come from checked schema mappings and aliases. Values use bind parameters. Typed fragments preserve the binder and result codec for PostgreSQL expressions that have no dedicated DSL method. Column nullability and SQL three-valued predicates remain part of the SQL type model.

Use one explicit mapping compiler. Register entities and construct immutable mapping descriptors at startup from generated Scala EE Reflection accessors and the Property resolution layer. Use `ClassRegistry` and `PropertyResolver`, Scala-only mapping annotations such as `@Entity` and `@Id`, and supported generated private construction through `derives PrivateAccess` where required. Entities are classes with observable holders and reference equality. Reuse typed scalar, list, set and map metadata. V1 defines explicit list/set association semantics. A persisted map requires declared key and value mappings, whether embedded or modeled as rows. Defer opaque IDs until the pinned Reflection version supports invoking the relevant accessors. Use UUID and Long codec-backed IDs in the initial slice. At mapping validation, check keys, nullability, ownership, version columns, relation direction, row constructors and codec availability. Schema migrations are SQL files managed by the application. Start with one table per entity, value-object column groups, and explicit join tables. PostgreSQL keys, constraints and defaults are authoritative. JPA, JPQL, entity subclass proxies, automatic dirty flushing, global sessions and second-level entity caching are outside the scope.

## 2. Property and relation state

Mapping must accept `Property[UUID]` with a third state. This draft proposes `PropertyState[+A]` with `Unset`, `Null`, and `Value(value)`. The same API works for value types and reference types. Nullability comes from mapping and validation policy. A `Value` carries a value of `A`.

```scala
val id: Property[UUID] = Property.unset[UUID]
val externalId: Property[UUID] = Property.unset[UUID]
externalId.setNull()
// id is Unset. externalId is Null. Both holders still have type Property[UUID].
``` Plain `get: A` succeeds for `Value` and has an explicit missing-value error for the other states. `state` exposes all three states for inspection and `setNull()` makes the operation explicit.

| State or SQL result | Insert through `merge` | Existing sparse command | Hydration |
|---|---|---|---|
| `Unset` | Omit the column, so its SQL default or generated behavior applies. A required application-supplied value fails validation. | Preserve the column. | Full entities select every mapped scalar. Omitted scalar projections return DTOs. |
| `Null` | Bind SQL `NULL` if the column is nullable. | Set SQL `NULL` if the column is nullable. | SQL `NULL` becomes `Null`. |
| `Value(a)` | Bind a typed value. | Set the supplied value. | A non-NULL column decodes to `Value(a)`. |

A previously loaded scalar changed to `Unset` fails existing graph merge. Sparse omission belongs to the command. A deliberate reset to the database default uses explicit SQL `SET … = DEFAULT`. Hydration calls state-aware generated accessors and preserves each Property holder's identity. JSON update omission leaves the target untouched and explicit JSON null invokes the target's null policy. JSON output and validation inspect state without triggering relation loads.

This is a change request against Scala EE Property 0.6 `5.1 and `6.5, which currently specify an initial value and ordinary raw null. Property must own state-aware construction, equality, event baselines, batching, bindings and tracked reads. Proposed baseline: a state transition invalidates tracked dependents even if a value-level projection yields the same fallback, and new state observers receive the full before and after states. The Property and JSON owners still need to settle typed value listeners, existing `Option` interoperability and validators for `Unset`. ORM implementation depends on this contract.

Relation availability is an ORM concern. A relation handle represents unloaded association keys or a complete loaded value. A complete to-one can be absent, and a complete collection can be empty. Every loaded to-many exposes its original `ListProperty` or `SetProperty` holder. Runtime mapping derives membership from that holder, and loading fills it in place. A filtered child view is a projection. It carries no authority to remove members. A relation loaded during a transaction can be read in memory after it closes. An unloaded handle needs its original live transaction and reports a precise scope error after closure.

## 3. Read compiler

Keep a single compiler pipeline using immutable descriptors and explicit inputs.

1. Normalize the typed query and fetch graph. Validate cycle boundaries, complete-association semantics, selected fields, legal joins and ordering.
2. Build a plan of root selection, joins and batch relation steps. Join bounded to-one edges when useful. Batch to-many edges by owner key. Deduplicate root keys before pagination. Use a total root order with a unique tie-breaker, and preserve it through graph assembly. Favor keyset pagination for traversing large ordered sets. Offset remains available for explicitly requested pages.
3. Render parameterized PostgreSQL statements and decode all rows using typed codecs. Assemble by mapped type and key in a transaction-local identity map. Allocate a canonical instance before wiring cyclic references. Keep decode and construct operations specialized by entity mapping when a realistic multi-entity benchmark establishes that the generic dispatch is material. Deduplicate associations using their declared keys. Preserve declared collection order and distinguish absent optional join rows by target key.
4. Hydrate only missing state of canonical entities during a general fetch. Explicit refresh may overwrite edits under a separately named API. Release cursors and read buffers at their scope boundary. Materialize or batch each root cursor window before executing its dependent statements. Projections may stream under a resource scope after cursor behavior is verified on each runtime.

A fetch such as `Order → customer, lines → product, shipments` can use one root statement with the customer and two child statements, plus product joins or a product batch. It avoids multiplying line rows by shipment rows. The selected root keys are the input to each dependent step, including steps using a root subquery. A repeated root predicate must preserve the initial page and snapshot. A supported multi-statement plan uses one connection and one transaction. When the caller requests a consistent graph snapshot, the transaction must use `REPEATABLE READ` or `SERIALIZABLE` from the start. With `READ COMMITTED`, later statements can see later commits. Applications select the isolation they need before the first query. Lazy reads use that same policy.

Within the active transaction, loading an edge may batch pending compatible keys already encountered in the same read cohort. Cap the keys, result volume, and queued relation groups. Emit plan diagnostics with root count, statements, row amplification and lazy loads. A warm plan cache stores immutable statement templates and decoder metadata keyed by normalized shape, mapping version, and relevant execution options. It holds no entities, result rows or parameter values. Any automatic shape choice should also be testable with an explicit fetch hint.


## 4. Write compiler and transaction semantics

The key architectural choice is immediate, explicit graph persistence. The transaction holds a map of canonical entities, snapshots of loaded writable state, transaction-local keys for new nodes, and relation coverage. Use the decoded row as the scalar baseline. A read-only transaction omits dirty subscriptions. The write-mode prototype evaluates `onInvalidate` bitsets and collection `ListStep` journals. For delivered changes, compare marked values with the baseline to cancel A → B → A. Property notifications can be queued inside an outer batch or a listener, so delivered events alone are insufficient at `merge`. The first correct implementation compares the state against its snapshot. Narrow this to candidates only when the Property contract provides a synchronous version/coverage check or when the executor can prove delivery completeness. Apply `netRemoved`, `Moved`, and `Permuted` against the loaded baseline to lower valid list mutations into SQL. Subscriptions are transaction-owned and disposed with it. Reading a database row twice never creates two writable instances in one transaction. Two supplied nodes that claim the same persistent identity with incompatible instructions cause a validation error.

### 4.1 Intent and ownership

| Input | Meaning |
|---|---|
| New graph | Create the explicitly new nodes, respecting ownership and insertion defaults. A conflicting assigned key is an insert conflict. |
| Existing transaction-local graph | Compare its initialized scalar properties and complete owned association memberships with their database baselines. Infer removals only from an authoritative complete owned collection. |
| Sparse existing command | Expected version plus explicitly changed fields and relation operations. Use named operations for add, remove, reorder and replace. Replacement is deliberate and verifies the owner's version. |

Each relationship declares its writing side and whether it is owned or shared. Owned children can be inserted, updated and removed through the owning root. Orphan deletion requires an explicit mapping rule. Shared targets receive no cascaded target writes or deletes. The graph can update the link on its owning side or reference a shared entity by key. Inverse relations are navigational. Reject an attempted inverse-only persistence change instead of silently reporting success. PostgreSQL foreign keys and uniqueness constraints enforce the invariants independently of graph traversal. Child moves across root aggregates require explicit authority over both roots and are deferred from the first release.

### 4.2 Planning and execution

Capture the supplied graph state at call time. Resolve the mutable objects into immutable write intents. Determine the affected roots and columns, and establish key/version preconditions before generating DML. Topologically order row and edge operations by foreign-key dependencies. Give stable ordering to equivalent work. Group eligible operations by statement shape, changed-column mask and dependency level. Benchmark typed `unnest` with aligned equal-length input arrays, bounded multi-row `INSERT` or `UPDATE … FROM (VALUES …)`, and JDBC batching. Use `unnest` where defaults, generated keys, duplicates and per-row version guards remain correct. One table may need multiple statements for different masks or dependency levels. Bind arrays for suitable reads. Ensure each update source key is unique and validate one returned key/version per expected update. Big bulk operations go through explicit PostgreSQL SQL or later staging support.

Multiple calls to `merge` on the same entity compare against the updated transaction-local baseline. No-op merges of versioned existing roots still verify the caller's expected version when one was supplied. Rows changed by merge and their `RETURNING` data become the baseline for subsequent plans in that transaction. A successful DML step can yield a result for the caller while the database transaction is still pending. The transaction wrapper returns its result after commit. If the connection drops during COMMIT, expose an indeterminate commit outcome with the original error. Reconciliation and application idempotency decide whether another attempt is safe.

For graph inserts, prefer application-generated UUIDv7 keys when those keys are already required for graph links. Server defaults, generated identities and computed values use `RETURNING`. Populate transaction-local identity and dependent statements from successful results. Correlate returned rows by a known stable key or an explicit mapping whose semantics guarantee correlation. Use per-row insertion when a generated-key batch lacks such correlation. Newly assigned server keys and versions are transaction effects. The merge receipt includes them keyed by caller-visible creation handles, and the same transaction associates a new object's identity with its assigned key. A second merge of that object uses its newly inserted transaction baseline. The initial API exposes them through the returned receipt and transaction-local state, and reselects or explicitly hydrates the public entity when the committed state is required. Where the API publishes returned defaults and versions into an observed entity after commit, do so on its owner with `Property.batch`. Skip the ORM tracker's own refresh events via `skipPending()` within that batch if subscriptions are still active. Establish safe publication outside a preexisting delivery batch so tracker suppression cannot discard unrelated pending edits. A post-commit listener failure must be distinguishable from a failed SQL commit.

For cyclic inserts, support a two-step nullable FK or independently known keys plus explicitly deferrable FKs, if the mapping and schema admit it. Validate unsupported cycles before running graph DML. Check affected foreign-key constraints by integration tests against the real schema. A required nondeferrable cycle with server-generated keys cannot use either plan. A mapping must define how ordered collection positions can be renumbered without transient uniqueness collisions, for example a deferrable unique constraint or two collision-free phases.

### 4.3 Concurrency and failure

Versioned roots are the concurrency boundary for owned graph mutations. Store a version column and increment it once per effective merge. Acquire the version guard on the root before child or link DML. Every path that mutates an owned graph, including application bulk SQL or another service, must participate in the same version protocol if those paths can race. PostgreSQL constraints still protect invariants across independent writers. A version check on a root alone cannot detect out-of-band child SQL that skips the protocol.

Consider two transactions that both read Order 42 at version 7. A removes a line and merges. B changes the quantity on that line from its stale view. A's conditional version update succeeds, and the line deletion and new version commit together. B's conditional version update, or PostgreSQL's corresponding serialization check at stronger isolation, fails before its child DML can succeed. Use stable order for acquiring multiple known root guards and surface retryable SQLSTATEs such as `40001` and `40P01`. A retry opens a new transaction and reconstructs inputs. Arbitrary application callbacks may include external effects, so blanket automatic replay is outside the API.

A SQL failure rolls back the transaction when its callback exits. Mark it failed immediately after a failed graph write so catching the exception in user code cannot allow a partial commit. Ordinary Property edits made by the application remain local values if SQL rolls back. Application notifications follow Property semantics. Domain effects that require committed data run after successful commit or through a database outbox. The identity map and relation loaders are disposed with the transaction on commit or rollback.

Mapped bulk SQL and identity-based ORM work need a coherent view. Initial rule: mapped-table DML runs in a dedicated SQL-only transaction with no graph identity map. General reads and typed projections can use that transaction as usual. A later mixed mode needs declared affected tables and key-based invalidation, including effects from cascades and triggers. For arbitrary SQL, use an explicit read-only or mutation-capable entry point instead of guessing effects from SQL text. Changes made by triggers to rows modeled as part of the current aggregate require a declared refresh policy.

## 5. Runtimes and module boundaries

| Layer | Responsibility |
|---|---|
| Shared Scala 3 | SQL AST and renderer, codecs and normalized value types, mapping descriptors, read/write planning, and graph assembly through generated Reflection and Property resolution. Platform-neutral contracts compile to JVM and Scala.js. Browser bundles may share mapped domain models without the SQL runtime. |
| JVM | Blocking pgJDBC on JDK 25 from a supplied `DataSource`. A request may run on a virtual thread. Compile and run integration tests on HotSpot and in a GraalVM native image. |
| Scala.js on Node.js | Same compiled planner, mapper, and domain code. Node-specific facades consume `pg` and expose its query completion to the Scala application. PostgreSQL access runs in-process in Node with no JVM sidecar. Validate reflection metadata, holder behavior and codecs through the Node SSR production bundle. |

Use an internal statement executor with common SQL and typed parameters, one physical connection per transaction, and driver-specific codecs for SQLSTATEs, UUIDs, timestamps, bigint, numeric and JSON. Normalize bigint and money with lossless representations. Treat time zones, NULL versus JSON null, arrays containing null elements and binary values as cross-runtime conformance cases. Node's default parsers and JVM driver coercions do not define the public mapping.

### 5.1 One graph engine and two execution boundaries

On the JVM, direct-style JDBC keeps the transaction callback, row hydration and mutations on its virtual thread. Each atomic property update can use a synchronous batch. Connection lifetime is bracketed by the caller. A pool, transaction deadlines and statement cancellation still apply with virtual threads. Use driver-provided batching and measured set-based SQL. Native-image and PostgreSQL conformance tests for driver behavior are a release gate. Building a PostgreSQL wire driver would greatly expand scope and has no baseline dependency.

On Node.js, use the standard async PostgreSQL driver on the request's JavaScript event loop. Bridge its promises to Scala `Future` at I/O entry points. Pure planning, materialization, diffing and property callbacks run synchronously in short event-loop turns. The shared engine consumes decoded driver results one statement at a time and produces the next command plus transaction-local state updates. The JVM interpreter runs these steps directly and Node composes the next steps across driver completion. The initial prototype uses explicit platform executors and ordinary Scala APIs. Factor a shared execution abstraction only if both interpreters need the same additional mechanism.

| Boundary | Invariant |
|---|---|
| Lazy loading | Inspect loaded state synchronously. An unloaded relation loads only via an explicit I/O operation through the originating transaction. A property getter, JSON mapper or validator never triggers SQL. Preloading gives ordinary in-memory traversal. |
| Transaction | Acquire a single client, start the transaction, wait for the callback and all accepted operations, then commit or roll back and release the client. A thrown exception, failed future or failed SQL command follows the rollback path. An outstanding database operation after the user callback completes is a programming error and forces rollback after the connection is safe to use. |
| Ownership | Pass the transaction as a Scala context parameter. Every Node graph has one request owner on one event loop, with no mutable graph transfer to workers and no reliance on a thread-local transaction. Reject overlapping commands on the same connection in the first version. Independent transactions can proceed concurrently. |
| Property batch | Await the driver before entering `Property.batch` and complete the batch during one synchronous turn. Capture merge intent before issuing the first statement. Entity changes while a Node merge is in flight belong to a subsequent merge. Preserve those local changes when processing returned fields. |
| CDI | Keep the core usable with explicit transaction scope. The CDI adapter uses an interceptor binding; on Node it follows the actual completion of the transaction effect and holds the request and validation scopes until cleanup. Prove async scope propagation and failure handling on the selected CDI build before exposing declarative async transactions. Ordinary self-invocation follows the CDI implementation's documented interception semantics. |
| Timeouts and failure | Bound database operations with server-side and client-side deadlines. Release or discard the pinned client only after the driver protocol is safe. Unknown commit outcomes are distinct from rollback. Measure main-loop delay on large decode and diff workloads, and bound page and batch sizes. |

The choice is conditional on a small Node vertical slice. It must keep all asynchrony at query, merge, explicit relation load and transaction boundaries, while application code uses ordinary Scala `for` comprehensions. Cross-runtime tests exercise a failed query, invalid repeated or overlapping use, rollback after a delayed callback, an abandoned future, and a request that suspends while another request uses a different transaction. The representative Node application path also measures request scope lifetime and renderer responsiveness. A synchronous Node worker bridge stays outside the baseline. A single portable API for applications that need to share their entire repository implementation is a separate ergonomics decision after the slice.

## 6. PostgreSQL as the only target

PostgreSQL 18 is the proposed baseline. Keep per-server capability detection to features whose version or deployment genuinely varies.

| Layer | PostgreSQL capability and use |
|---|---|
| Planner and write executor | `RETURNING` for keys, defaults and version checks. Bounded multi-row writes, typed array binds with `ANY`, `VALUES` and set-based link changes. Use `ON CONFLICT` only for explicit application upsert semantics with a declared conflict target. ORM `merge` preserves insert/update/version intent and may emit multiple statements. |
| SQL DSL and codecs | Native UUID, arrays, JSONB, composite values, date/time and numeric types. Embed values when they have no independent identity, referential integrity, or separate update needs. Use normalized association tables for shared entities and relational links. Typed fragments cover range types, full-text operators, lateral joins, windows and PostgreSQL-specific CTEs. Add dedicated DSL operators when common queries establish their shape. |
| Schema and transaction policy | Foreign keys, unique, check and exclusion constraints, generated columns and defaults, partial and expression indexes, row-level locks, and explicit isolation. App-managed migrations can choose native index families, row-level security or partitioning. Keep tenant scope and connection reset explicit wherever role or session settings are used. |
| Bulk path after baseline | Evaluate `COPY` into staging plus set-based DML for offline import and large graph batches. Evaluate `LATERAL` and server-side JSON aggregation for selected projections. Promote either after testing data shape, planner behavior, transfer/decoding cost and the requisite consistency semantics. |

Expose rendered SQL with safe parameter shape diagnostics, plan/counter tracing for lazy loads, and SQLSTATE mapping for conflict failures. Provide an application-owned way to collect `EXPLAIN (ANALYZE, BUFFERS)` on suitable workload statements. Developer tooling separates parameter types and counts from values. Keep both PostgreSQL's execution plan and the ORM's graph plan inspectable.

## 7. Hibernate comparison and release gates

Use a maintained Hibernate ORM release with normal transactions, fetch graphs, appropriate fetching and JDBC batching enabled, and bound parameters. Publish the exact version, config, schema, dataset, mappings, flush/write timing and transaction isolation. Include the tuned Hibernate mapping and a handwritten SQL control. Compare committed transactions and materialized graphs with equivalent semantics. Run JVM ORM comparisons against Hibernate and direct Node `pg` measurements for the Scala.js backend. The target is comparable performance and correctness for the agreed workload set. Record any workflow outside that set explicitly.

| Gate | Evidence before release |
|---|---|
| A · Foundation | Tri-state Property tests across JVM, native image and Node. Generated Reflection and resolution can read/write the same mapped entity in each runtime. Node async slice completes a transaction, lazy load, forced disconnect and timeout with the normal driver. Verify both cross-request isolation and notification scheduling. |
| B · Graph reads | Root pagination, optional to-one, multiple to-many branches, shared references, relation cycles, two isolation modes and lazy out-of-scope errors. Verify SQL statement counts and that fetching two collections avoids Cartesian growth in the plan. |
| C · Graph writes | Generated keys, mixed insert/update, optimistic conflicts, owned collection diffs, ordered collections, permitted FK cycles, rejected conflicts, SQL rollback, and immediate read-your-writes. Interleave two actual PostgreSQL connections in failure and concurrency cases. Check loss of a PostgreSQL connection during a Node transaction. |
| D · Performance | Compare indexed point lookup, a paginated graph with two high-fan-out collections, and an aggregate save with a mix of unchanged, new, updated and orphaned children. Measure p50/p95 latency, throughput, SQL round trips and rows, bytes transferred, allocations, concurrency conflicts, and Node event-loop delay. Add skew, cold/warm runs and concurrency. Benchmark thresholds follow the first repeatable baseline and are set before optimization work. |

The initial vertical slice is Order with a shared Customer and owned Lines, one PostgreSQL database and the same schema/mapping on both runtimes. It must create, load, lazily fetch, edit, merge, and demonstrate a stale write conflict. Build the Property revision and Node async prototype first because their outcomes can change the API. Extend the next slice with a second collection, ordering and controlled bulk workloads. Measure hydration and dispatch over approximately 50 mapped entity types and record allocations for both tracked and read-only graphs before tuning listeners or accessors.

## Review status

The owner supplied the Reflection and Property architecture review used in this revision. A fresh Claude Code consultation and Fable MAX review were launched. Both failed before returning content because the local CLI could not resolve the API endpoint. The draft and the async prototype criteria await that independent review.

## References

- Scala EE Property 0.6, §§ 5.1, 6.5, 12 and 14, `docs/ARCHITECTURE.md` in `scala-ee-property`.
- [Hibernate ORM User Guide](https://docs.hibernate.org/orm/7.2/userguide/html_single/), fetching, batching and locking.
- [PostgreSQL 18 transaction isolation](https://www.postgresql.org/docs/18/transaction-iso.html), [INSERT and conflict targets](https://www.postgresql.org/docs/18/sql-insert.html), [DML RETURNING](https://www.postgresql.org/docs/18/dml-returning.html), and [COPY](https://www.postgresql.org/docs/18/sql-copy.html).
- [pgJDBC configuration](https://jdbc.postgresql.org/documentation/use/), and [node-postgres transaction handling](https://node-postgres.com/features/transactions).
