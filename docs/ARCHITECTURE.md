# Scala EE ORM — Architecture

**Draft 0.80 · 31 December 2026 · 2.1.0 is released; `master` is 2.2 in development**

Scala EE ORM maps aggregates of property-based Scala 3 classes to PostgreSQL 15 or later. An ordinary graph load, a
changed aggregate save, a delete or a query takes **one atomic SQL statement and one round trip**. An unchanged
save takes none. A locking load or a locking query takes two statements (4.5). A web request can perform several operations (4.3).
Transactions cover locks, consistent reads across statements and changes that must commit together.

This revision keeps the aggregate, snapshot and SQL design of draft 0.2. It adopts Property's canonical paths
for queries and fetch plans (4.2, 7) and proposes an execution model for Node.js alongside Servlet and the JSON
mapper (10.1). Draft 0.4 records the owner's decisions of 8 December 2026 (section 14, E-O14): Q-O1 to Q-O4 and
Q-O6 and Q-O8 to Q-O11 as recommended, and Q-O5 as WebAssembly with JSPI, one direct-style `Session` on every
platform. Draft 0.5 records his answer to Q-O7 and Q-O12: collections load **on access**, like Hibernate's, in chunks an
annotation sets, and fetch plans are withdrawn (Q-O2). Section 4.2 is the loading model now; 3.1, 3.2 and 5.1 follow
it, and where other sections still speak of fetch plans, 4.2 overrides them. Draft 0.6 records Q-O13 and Q-O14 as
recommended. No question is open. Draft 0.7 records AP0's first part on PostgreSQL 19 (`docs/ap0/report.md`,
E-O16 to E-O18): G1 met, the assertion of 5.4 verified, and the Order slice built and tested on the JVM with an
ORM-side stand-in for XR-O2. Draft 0.8 records phase 1 on the JVM (`docs/phase1/report.md`, E-O19, E-O20): aggregates
of any fixed depth with owned lists, sets and to-one entities, value arrays, `jsonb`, `@Embedded`, `saveAll`, `refresh`,
`retrying`, read-only sessions, validation before SQL, and `plan_cache_mode = force_generic_plan` for the ORM's
connections (5.5 point 3). Draft 0.9 records phase 2 on the JVM (`docs/phase2/report.md`, E-O21, E-O22): the query language of 7 with
joins, projections, keyset paging, `sql"…"` and bulk statements, G4 met for queries, and the owner's twelve decisions
of 8 December 2026 on the ORM's open points (section 14.2). Draft 0.10 replaces the stand-in for XR-O2 with Property's own state "not loaded" (Property 7.9, E-O24): every read or write of an owned collection loads it, and `holder.loaded` is gone. Draft 0.11 records phase 3 on the JVM (`docs/phase3/report.md`, E-O25, E-O26): the schema module, `ormValidate`, `ormVerify` and the sbt plugin. Draft 0.12 records G3 on loopback (`docs/g3/report.md`, E-O23, E-O27). Draft 0.13 records phase 4 (`docs/phase4/report.md`, E-O28, E-O29): the same `Session` on Node.js linked to WebAssembly and in a native image (G2 for the runtimes), the changes `save` returns, save observers, and the validation, CDI, JSON mapper and servlet modules. Draft 0.14 records phase 5 (`docs/phase5/report.md`, E-O30): tenants (8.1), localized text (8.2), single-table inheritance (3.5) and the pilot, the application's gallery ported under `pilot/`. Draft 0.15 records Property Policy's PP4 on the ORM (`docs/pp4/report.md`, E-O31): the module `scala-ee-orm-policy` (XR-PP2), and `Ref.id` a stored value. Draft 0.16 records the owner's decision on XR-O4 (14.1, 14.2): the mapper's reference SPI comes after 1.0, in the mapper's 1.1. Draft 0.17 records G3-F3 (`docs/perf-alloc/report.md`, E-O32, E-O33): the page allocates 39 % less, 1.9 instead of 3.1 times Hibernate's bytes, and its median is about 10 % shorter. Draft 0.18 records the owner's decision Q-O15 (14.2 point 14, 14.3): in 1.1 an owned entity may name its owner with `@Owner`, set at once when it is added to or removed from its owner's collection; this needs a synchronous hook in Property 1.1 (XR-O5) and a rule in the mapper's 1.1 (XR-O6). 1.0 is unchanged. Draft 0.19 asks Q-O16 (14, 14.4): the owner wants SQLite beside PostgreSQL; the analysis proposes a dialect SPI, keeps the public API free of dialects, and recommends SQLite as a module of 1.1 with the SPI's seams settled before 1.0. Draft 0.20 records the owner's answer (b) and the seam as built: `spi.Dialect`, `Database(source, dialect = Dialect.postgresql)`, PostgreSQL's statements, query rendering, binding, failures and DDL behind it (14.4, E-O35). Draft 0.21 records the owner's decisions on the browser (Q-O17, 14.5): SQLite in a Web Worker, OPFS, one tab, plain JavaScript first, no synchronisation. Draft 0.22 records SQLite on the JVM as built (14.4, `docs/sqlite/report.md`, E-O37) and the owner's decision on schema changes: an ORM DDL manager after `hibernate-ddl-manager` in 1.1, for PostgreSQL and SQLite (14.6, E-O38). Draft 0.23 records SQLite on Node.js (`node:sqlite`, plain JavaScript) and G2's SQLite row (E-O39). Draft 0.24 records the ORM DDL manager's core (14.6, E-O40). Draft 0.25 records the browser module as built (14.5, `docs/browser/report.md`, E-O41) and the owner's yes to the Scala hook per revision (14.6, 14.2 point 17). Draft 0.26 records the DDL manager's remaining items as built: backfills, the hook per revision, the check of the live database and the sbt preview (14.6, E-O42). Draft 0.27 records the plan of 1.1 and the owner's decisions on it (14.7, E-O43): `1.0.x` for the release of 1.0, i18n in the ORM, and a fallback chain that ends in `en`. Draft 0.28 records the owner's refinement of D-I3: after `en`, the language the value has (14.7, 8.2). The database experiments belong to draft 0.2. The new evidence comes from
the sibling projects (E-O11 to E-O13), and the integrated ORM still needs the tests in section 15.
[Draft 0.1](Scala-EE-ORM-Architecture.md) is preserved for comparison in Appendix A.

## How to read this document

Statements carry the markers of the sibling documents:

| Marker | Meaning |
|---|---|
| **[V]** | Verified within the scope of the cited experiment or source review (section 16) |
| **[R]** | Requirement: stated by the owner or by a sibling document |
| **[D]** | Decided elsewhere: by the owner or a sibling project; taken as given here |
| **[P]** | Proposed: this document's design; becomes [D] when the owner agrees |
| **[A]** | Assumed: plausible, not verified; each one has a gate in section 15 |
| **[Q]** | Question for the owner (section 14) |

The database experiments ran on **PostgreSQL 18.6**. Features specific to 19 remain **[A]**. Timings on the
development machine over loopback varied by a factor of two (5.5). They indicate orders of magnitude.
The examples show the proposed ORM API in direct style unless marked otherwise (10.1). AP0 settles signatures.

## Contents

1. Summary
2. Starting point
3. The model
4. Operations
5. One statement per operation
6. The wire format
7. The query language
8. Tenant, locale, validation, events
9. Schema
10. Platforms, modules, build
11. PostgreSQL 19 in this design
12. Alternatives considered
13. Risks and assumptions
14. Questions for the owner
15. Roadmap and gates
16. Evidence

Appendix A: comparison with draft 0.1

---

## 1. Summary

### 1.1 Seven decisions

| # | Decision **[D]** (Q-O1 to Q-O3, Q-O6, Q-O9; E-O14) | Instead of | What it buys |
|---|---|---|---|
| 1 | **The aggregate is the unit**: a root and everything it contains | Rows, and a session-wide object graph | The unit of consistency, of locking and of a web form is one thing; ownership needs no configuration (3.1) |
| 2 | **One statement per write; one per load step** | A sequence of statements per operation | A save, a delete and a query are one statement and one round trip (5). A load reads the roots with their columns in one; each collection or reference that is accessed later costs one more, for a chunk of owners (4.2, Q-O12) |
| 3 | **JSON is the wire format in both directions** | Driver codecs per type and per runtime | pgJDBC and node-postgres become pipes; the JVM and Node.js receive the same bytes (6) |
| 4 | **Collections and references load on access, in chunks** (Q-O7, Q-O12) | Fetch plans (withdrawn, Q-O2) | What is not used is not read; an annotation sets how many owners one statement serves (4.2) |
| 5 | **Save is a diff against the snapshot the entity carries** | `merge` with three intents; change listeners | One algorithm; "new" means "has no snapshot"; no third Property state (3.3, 4.3) |
| 6 | **One structural model for queries** | Entity instances as aliases or a generated companion model | Property captures typed paths. The ORM binds those paths to SQL aliases, joins and columns (7) |
| 7 | **Schema, tenant, locale and validation belong to the mapper** | Leaving them to the application | The existing application has all four (2.2) |

### 1.2 What it looks like

```scala
import com.anjunar.scalaee.property.path.*           // each, eachKey, eachValue

@Table("orders")
final class Order extends Root:                       // an aggregate root: id and version come from Root
  val status   = Property(OrderStatus.Open)
  val customer = Property(Ref.empty[Customer])        // a reference to another aggregate: a value, never a proxy
  @BatchSize(16)                                      // 4.2: one statement loads the lines of up to 16 orders
  val lines    = ListProperty[OrderLine]()            // ownership is containment; loaded when first accessed
  val note     = Property(Option.empty[String])       // a nullable column
  @Generated val createdAt = Property(Instant.EPOCH)  // filled by the database, read back by the save

final class OrderLine extends Entity:                 // lives and dies with its order
  val product  = Property(Ref.empty[Product])
  val quantity = Property(1)

def addLine(orderId: UUID, productId: UUID, quantity: Int)(using s: Session): Order =
  val order = s.get[Order](orderId)                   // one statement: the order's columns
  val line  = OrderLine()
  line.product.set(Ref(productId))
  line.quantity.set(quantity)
  order.lines.add(line)                               // first access: one statement loads the lines
  s.save(order)                                       // ONE statement: version guard and one insert, atomic
  order

val open: List[Order] =                               // whole aggregates
  s.query[Order].where(o => o.status === OrderStatus.Open && o.createdAt < cutoff)
    .orderBy(o => o.createdAt.desc).limit(50).list

val perCustomer: List[(String, Long)] =               // typed rows
  s.query[Order].join(o => o.customer).groupBy((o, c) => c.name.col).select((o, c) => (c.name.col, count)).list
```

### 1.3 What was measured

| Claim | Result | Evidence |
|---|---|---|
| An aggregate save (root guard, child insert, update, delete, reordering) is one atomic statement | Holds, including foreign keys in either order, mutually dependent foreign keys, a stale version, a forged child id | **[V]** E-O2 |
| Two concurrent writers of one aggregate cannot both win | The second waits for the first, then finds its guard empty (READ COMMITTED) or fails with a serialization error (REPEATABLE READ) | **[V]** E-O3 |
| One statement is faster than the classic sequence of statements | Through pgJDBC on loopback: 205 µs against 302 µs per save, 34,500 against 18,600 saves/s on eight connections (`synchronous_commit` off); the gap grows with every 0.1 ms of network latency | **[V]** E-O5 |
| …but not the cheapest possible form | Five plain statements sent in one round trip take 117 µs: the round trip is what counts, not the single statement (5.5) | **[V]** E-O5 |
| A graph read is one statement at no relevant cost | A page of 50 orders with customer, 400 lines, products and 100 shipments: 1.2–2.3 ms as one statement, 0.7–1.9 ms as three; the spread between runs is larger than the difference | **[V]** E-O4 |
| One statement shape serves any subset of changed columns | A masked update leaves an untouched 100 kB value in place (55 kB of WAL for 200 rows instead of 41 MB) and stays a heap-only update | **[V]** E-O6 |
| JSON carries every value without loss between PostgreSQL, the JVM and JavaScript | With three rules (6): `bigint` and `numeric` as text, UTC, ISO intervals | **[V]** E-O2 |
| The original alias-instance DSL could emit executable SQL | The Scala 3.9.0 prototype rejected `o.status === 5` and PostgreSQL ran its statements. This is the draft 0.2 baseline | **[V]** E-O7 |
| A query and a fetch plan can cross `Ref` without alias instances | Property's pilot captures typed paths, renders SQL and resolves a graph against an in-memory store. Running this DSL against PostgreSQL is AP0 G4 | **[V]** E-O11 |

### 1.4 What is deliberately not there

* **No proxy.** Loading on access (4.2) is done by the collection holder and by `Ref`, not by a generated subclass.
* **No flush.** Nothing is written unless `save` or `delete` is called.
* **No `merge`, no detached state, no cascade settings.** An entity carries its snapshot; ownership is containment.
* **No inverse collections.** `customer.orders` is a query, not a member. In 1.1 an owned entity may point back at its owner (`@Owner`, Q-O15, 14.3); that is containment, not an inverse collection.
* **No second-level cache, no JPQL, no dialects.** PostgreSQL is the only target **[R]**.
* **No driver of its own.** pgJDBC on the JVM, node-postgres on Node.js.

---

## 2. Starting point

### 2.1 What is kept from draft 0.1, and what is reopened

Kept **[R]**: PostgreSQL only; the JVM, a GraalVM native image and Scala.js on Node.js with one mapping model and one
behaviour; mapping, consistency and throughput at the level of a production Hibernate application; nothing loads
implicitly; one SQL DSL; direct style on the JVM.

Draft 0.1 named three further points as set by the owner. This proposal reopens them, because the owner allowed it;
each is a question in section 14:

| Set in draft 0.1 | Here | Why |
|---|---|---|
| Explicit lazy loading (`relation.load()`) | Loading on access, in chunks (draft 0.5, Q-O12). Drafts 0.2 to 0.4 had fetch plans | The owner's choice: a collection is empty until it is used, as in Hibernate. It needs an open session (not a transaction) and, on Node.js, WebAssembly with JSPI (4.2, Q-O5) |
| Explicit `merge` for graph writes | `save` | With the snapshot in the entity there is one case, not three (Q-O3) |
| A third scalar Property state, without `Property[Option[UUID]]` | Not needed | Property decided the opposite: "there is no 'unset' state" (Property 4.5 **[D]**). Identifiers are assigned at construction, so nothing has to be unset (3.3, Q-O1) |

### 2.2 What the existing application does with Hibernate

A text survey of the owner's current stack (Hibernate 7.4, about 197 entities) **[V]** E-O8; counts are approximate.

| Found | Consequence here |
|---|---|
| Client-assigned UUID identifiers; `@Version var version: Long = -1L`, "new" is `version == -1` | Kept as it is (3.3) |
| 45 owned `@OneToMany` with `cascade = ALL` and `orphanRemoval` | Containment: a `ListProperty` or `SetProperty` of child entities (3.1) |
| 156 lazy `@ManyToOne`, 11 `@OneToOne`, 6 `@ManyToMany` | `Ref[T]`; a set of references is a link table (3.2) |
| 10 `@ElementCollection`, 9 `@OrderColumn`, 41 `@OrderBy` | Array columns; a position column kept by the mapper; a declared order (3.4) |
| 38 named entity graphs with 73 subgraphs, used for fetching **and** for the JSON shape | Loading on access with `@BatchSize` (4.2, since draft 0.5); `View[E]` for document selection, as canonical paths (4.3) |
| A request-scoped `EntityManager` bound to tenant and locale, passed as `using EntityManager` in 383 places | A request-scoped `Session` bound to tenant and locale, passed as `using Session` (4.1) |
| A transaction around every request (open session in view) | Not needed: operations are atomic; a request holds no connection between them (4.5) |
| Optimistic check by the client's version, then `PESSIMISTIC_FORCE_INCREMENT`; 53 uses of `PESSIMISTIC_WRITE` | The version guard is part of every save; a lock on the root row locks the aggregate (4.5) |
| 413 JPQL strings (joins, grouping, `case`, unions, subqueries, `similarity()`), a criteria-based search with paging, 44 bulk statements | The query language exposes PostgreSQL directly, with a typed `sql` escape (7) |
| `@TenantId` discriminator; translations in a table per entity, one locale per session | Both injected by the statement compiler (8) |
| Schema evolution from mapping metadata with stable `@SchemaId`s (1,583 uses), no migration files | Carried over as the schema module (9) |
| The old JSON mapper uses an `EntityLoader` | The caller supplies the root. A request-scoped `EntityResolver` resolves nested identities in rounds before the mapper applies changes (4.3) |
| Browser models are hand-written mirrors of the entities | The same class serves both: the API module links in the browser (10.2) |
| An entity cache (Infinispan) for a few entities | Out of 1.0 (Q-O11) |

### 2.3 What the sibling projects fix

| Fact | Source |
|---|---|
| A scalar property always has a value; absence is `Property[Option[T]]` **[D]** | Property 4.5, 6.5 |
| A write of an equal value is suppressed: no state change, no event **[D]** | Property 6.3 |
| The ORM owns identity, ownership, cascading, loading and dirty tracking; lazy loading is "planned through explicit references, not proxies"; the ORM may track by listeners or by snapshot **[D]** | Property 14.1, 14.3 |
| A freshly constructed entity has no listeners, so hydrating it notifies nobody **[D]** | Property 14.2 |
| Properties and the objects that hold them are confined to one thread **[D]** | Property 16 |
| `PropertyResolver` exposes logical properties per applied type and holders per instance. A persistent holder must be stable (`isStable`) | Property 12.4 |
| **[D]** `PropertyPath[E, V]`, `PathCapture` and `PropertyResolver.resolve` are part of Property's 1.0 design. The ORM pilot exercises `Ref` paths | Property 23, Q-P60, A-P11, E-O11 |
| **[V]** JSON Mapper J4 has path-based views, a synchronous `EntityResolver` and separate preparation and application phases. Its reference SPI is still open | JSON Mapper 7, 9.4, 16.4, XR-J4, E-O12 |
| **[D]** Servlet on Node.js supports the buffered and asynchronous contracts in its design. Direct style with JSPI is built since Servlet S4 (`ServerOptions.DirectStyle`), and Scala EE JAX-RS blocks a request through it (its 8.1) | Servlet 7.3, 12.5–12.6, Q-S1, E-O13 |
| `ClassRegistry` answers `subtypesOf`, `annotatedWith`, `resolve`; no run-time reflection, no bytecode generation; Scala annotations; the core runs on Scala.js | Reflection 9.4, 13.7 |
| Build-time checks run in a forked JVM over the run-time class path, cached by sbt 2 (`cdiValidate`) | CDI 3.4, 12.4 |
| Transactional observers come from "Scala EE Transaction" through an SPI | CDI N-C6, 8.4 |
| The ORM validates before it writes and supplies a `TraversalPolicy` that stops at what is not loaded **[D]** | Validation 9.6 (XR-V4) |

### 2.4 What PostgreSQL 19 adds

PostgreSQL 19 was released on 19 November 2026 **[V]** E-O1. What matters here: `error_on_null()`, `INSERT … ON CONFLICT
DO SELECT … RETURNING`, the `WAIT FOR LSN` command, `pg_plan_advice` and `pg_stash_advice`, quicker foreign-key
checks, `lz4` as the default TOAST compression, `NOTIFY` that wakes only listening backends, `COPY TO` in JSON format.
Not in its release notes: SQL/PGQ, `FOR PORTION OF`, `GROUP BY ALL` **[V]** E-O1. Section 11 says where each feature
is used.

---

## 3. The model

### 3.1 Aggregates: ownership is containment

**[P]** An **aggregate** is a root entity and everything it contains. Three kinds of class exist:

| Kind | Declared as | Table | Identity | Version |
|---|---|---|---|---|
| Root | `extends Root` | Its own | `id` | `version`: guards the whole aggregate |
| Owned entity | `extends Entity`, held in a `ListProperty`, `SetProperty` or `Property[Option[…]]` of its owner | Its own, with a foreign key to the owner, `ON DELETE CASCADE` | `id` | None: every change bumps the root |
| Value | An immutable class with a codec, or an `@Embedded` class of properties | Columns of the owner, or one `jsonb` column | None | — |

The type of a member says everything a JPA mapping needs four attributes for:

```scala
val lines    = ListProperty[OrderLine]()         // owned, ordered: insert, update, delete and position follow the list
val stamps   = SetProperty[Stamp]()              // owned, unordered
val customer = Property(Ref.empty[Customer])     // a reference: only the foreign key is written, never the customer
val watchers = SetProperty[Ref[User]]()          // references: a link table of this aggregate
val tags     = SetProperty[String]()             // values: a text[] column
```

Rules **[P]**:

1. An aggregate is **saved** whole and **loaded** on access (Q-O7, Q-O12): a collection of owned entities or of
   references is unloaded until it is first read or written, then loaded whole, by one statement for a chunk of
   owners (4.2). An unloaded collection is not empty: the holder has a state "not loaded" (XR-O2 to Property), and
   `save` leaves it alone (4.3). A collection of values (an array column) comes with its row. What grows without
   bound is still better an aggregate of its own, queried with paging (7).
2. An owned entity type has exactly one owner type. Moving a child to another aggregate is a delete and an insert.
3. There are no inverse members. "The orders of a customer" is `s.query[Order].where(_.customer.is(customer))`.
   **[D]** Q-O15: in 1.1 one exception, the way back from an owned entity to its owner (`@Owner`, 14.3). References
   (`Ref`) between aggregates keep no other side.
4. Owned entities may own entities; the root's version guards all levels. **[V]** Three levels, a set and a to-one entity: one
   statement per save, the assertion below the first level, deeper load steps checked against the root's version
   (E-O20). A map of owned entities is not mapped; a list or a set is the form (phase 1 report, P1-F5).

Roots are found as `registry.subtypesOf[Root]` (Reflection 9.4); no annotation is needed to make a class persistent.

### 3.2 References

```scala
sealed trait Ref[T <: Root]:
  val id: Option[UUID]                // a stored value, so that a policy's owner path reads it (E-O31)
  def get: T                       // the target, loaded on first access through the session (4.2, Q-O14)
object Ref:
  def empty[T <: Root]: Ref[T]     // no target: a NULL foreign key
  def apply[T <: Root](id: UUID): Ref[T]    // a target known by its key
  def of[T <: Root](target: T): Ref[T]      // a target at hand
```

**[P]** A `Ref` is an immutable value with three cases: empty, an id, an id with its loaded target. It is its own
optional: a required reference is a constraint (`@Required`, a `NOT NULL` column), not another type. The cases are
unequal as values, so that resolving a reference in place (`Ref(id)` becomes `Ref.of(customer)`) is a change a UI
sees, while the column value, the id, is unchanged and the save writes nothing. Verified against the real Property
core: an equal write raises no event, resolving raises one, the id is the same **[V]** E-O7.

Setting a reference in trusted application code needs only its key. `line.product.set(Ref(productId))` does
no SQL. A reference supplied by a client goes through the application's resolver (4.3).

**[P]** The ORM API ships Reflection metadata for the generic `Ref[T]` trait, including its parameterless `get`
member and the type it returns. The path resolver needs that metadata even if every runtime reference is
unloaded (Property A-P11). Section 7.2 describes how the ORM interprets the step.

### 3.3 Identity, version, "new"

```scala
trait Entity:
  val id: Property[UUID] = Property(Uuid7.next())     // assigned at construction, on the JVM and in the browser
trait Root extends Entity:
  val version: Property[Long] = Property(-1L)         // -1: never saved
```

* **[P]** Identifiers are UUID version 7, assigned when the object is constructed. A graph has its keys before it is
  saved; that is what lets parent and children be inserted in one statement, lets a browser create entities, and
  lets JSON match elements by id. PostgreSQL 18's `uuidv7()` is the same format for rows created in SQL.
* **[P]** Each entity carries the **snapshot** of what was last read from or written to the database, in a slot the
  mapper owns. An entity without a snapshot is new. There is no detached state: an entity loaded anywhere can be
  saved by any session of the same database.
* **[P]** The `version` property is the expected version of the next save. A JSON merge that writes the client's
  version into it makes the guard span the user's think time, with no further code; that is today's "check the
  client's version, then force an increment" (2.2), done by the save itself.
* **[P]** No third Property state. Every case draft 0.1 gave it has a home: an identifier is never unset; a nullable
  column is `Property[Option[T]]`; a column the database fills (`@Generated`: a default, a generated column, a
  trigger) is never sent and is read back with `RETURNING`; "leave this column alone" is the diff (Q-O1).

Base traits rather than annotations alone, because they give the compiler what annotations cannot: `save` takes a
`Root`, `Ref[T <: Root]` cannot point at an owned entity, and the snapshot has a place (Q-O6).

### 3.4 Values, columns, collections of values

| Scala | PostgreSQL | Note |
|---|---|---|
| `Property[String]`, numbers, `Boolean`, `UUID`, date and time types, `BigDecimal` | The matching scalar type, `NOT NULL` | |
| `Property[Option[T]]` | The same, nullable | |
| `Property[E]`, `E` a Scala 3 enum | `text` with a check constraint | Readable in SQL, extensible without `ALTER TYPE` |
| `Property[V]`, `V` an immutable value with a codec | One column | Money, e-mail address, a range |
| An `@Embedded` member whose class holds properties | Its columns, prefixed | Property 13.6: a plain member is merged into, not replaced |
| `ListProperty[V]`, `SetProperty[V]` of values | An array column | Replaces `@ElementCollection`: no table, no join |
| `MapProperty[K, V]`, a `Json`, or a `String` marked `@JsonColumn` | `jsonb` | 1.1, WP12 |
| `Property[T]` with `@Convert(converter)` | The converter's column type | 1.1, WP12: `ColumnConverter[T, C]` |
| `@Localized val title = Property("")` | `jsonb`, one key per locale | 8.2 |
| `@Generated val createdAt = Property(Instant.EPOCH)` | Filled by the database, read back | |
| `computed { … }` | Nothing | Derived values are not persistent |

**[V]** Value arrays, `jsonb` maps and `@Embedded` columns are built and tested, masks included (E-O20). An
`@Embedded` class needs `@reflect` of its own (P1-F9); since 1.1 `@Generated` is read back for owned entities too, in the write's own answer (P1-F4, WP3, `docs/wp3/report.md`).

Large values (`bytea`, long text) that should not travel with every load get a `Deferred[T]` value type after 1.0:
explicit, like `Ref` **[V]** (1.1, WP12b: `Property[Deferred[T]]`, no load selects the column, `get` reads it on first access).

### 3.5 Inheritance

**[P]** One table per hierarchy with a discriminator column, and unmapped base classes whose members land in each
subclass's table. These are the two forms the existing application uses (6 hierarchies, 28 entities under mapped
superclasses, E-O8). The discriminator values come from Scala 3 `sealed` hierarchies where the hierarchy is sealed,
so the build-time check knows it is complete. Joined and table-per-class inheritance are not planned.

**[V]** (E-O30, `docs/phase5/report.md` 3) Built as `@Discriminator`: on an abstract class it makes the base of a
hierarchy (`column`, by default `type`), on a concrete subclass it gives the value (by default the simple name); an
abstract class without it stays a mapped superclass. The variants come from Reflection's registry, which is complete at
run time and in `ormValidate`, so a `sealed` hierarchy is not required. The base's table holds every variant's columns,
nullable where only some variants have them; the discriminator column is `text not null` with a check over the values.
A row is hydrated as the class it names, one instance per row whichever type asked; a variant's query, `find` and `Ref`
see its own rows only. A hierarchy can be a root or owned. In 1.0 owned collections and `@Generated` members are
declared on the base. Since 1.1 (WP3, `docs/wp3/report.md`) a variant may declare its own `@Generated` members and its own
owned lists and sets; an owned to-one entity of a variant is still refused.

### 3.6 Names and annotations

Table and column names are the snake-case class and member names, always quoted; a reference's column is
`<member>_id`, an owner's key `<owner>_id`, a list position `position`. Annotations exist only to deviate or to add
what a type cannot say: `@Table`, `@Column`, `@Required`, `@Unique`, `@Index`, `@Generated`, `@Embedded`, `@JsonColumn`, `@Convert`, `@Transient`, `@JoinTable`, `@OrderColumn`,
`@Localized`, `@OrderBy`, `@Discriminator`, `@SchemaId` (9). They are Scala annotations read through Reflection
(Reflection 8); the mapper defines no Java annotation.

---

## 4. Operations

### 4.1 `Database` and `Session`

```scala
val db = Database(config)                       // application scope: mapping, statement texts, connection source

db.session(tenant, locale):                     // a context function: Session ?=> A
  ...
```

| | `Database` | `Session` |
|---|---|---|
| Lives | As long as the application | As long as a request or a job step |
| Holds | The mapping model, compiled statements, the connection source | Tenant, locale, an identity map, at most one open transaction |
| Execution | Safe to share | Confined with its entities to one request or job. On Node.js, one operation at a time including while a driver call is pending (10.1) |
| Connection | — | **None between operations.** Each operation leases one for one statement; a transaction pins one |

**[P]** Session rules:

1. **Identity.** Within a tenant-bound session there is one instance per mapped root hierarchy and id.
   Reusing an instance preserves local edits. A fetch may fill missing references. Only `refresh` overwrites state.
2. **No hidden writes.** Closing a session writes nothing. In development mode it reports roots that differ from
   their snapshot and were never saved, the one habit a flush-based code base has to unlearn.
3. **Passing.** Code uses `(using Session)`, on every platform (Q-O5, 10.1). CDI provides it within its request
   context (8.4).

### 4.2 Loading

**[D]** (Q-O7, Q-O12, E-O15) Loading on access, as Hibernate's lazy collections with `@BatchSize`; fetch plans and
`Session.fetch` are withdrawn (Q-O2).

```scala
s.find[Order](id): Option[Order]                  // the root's columns and value arrays; collections unloaded
s.get[Order](id): Order                           // or NotFound
s.query[Order].where(…).list                      // the same for every root that matches
order.lines.size                                  // first access: loads the lines (one statement, a chunk)
```

* **[P]** What `find`, `get` and a query read: the root and its owned to-one entities with their columns, value
  arrays and `jsonb` columns, references as ids. Every `ListProperty`, `SetProperty` or `MapProperty` of owned entities
  or of references starts **not loaded**.
* **[P]** The first read or write of an unloaded collection loads it whole, through the session that loaded its owner.
  `@BatchSize(n)` on the member (or on the owning class, for all its collections) makes that statement load the same
  collection for up to `n` owners of the session that still have it unloaded, the accessed one first, as Hibernate's
  batch fetching does. Without the annotation `n` is the session's default, `Session.defaultBatchSize`, 1 unless set
  **[D]** (Q-O14). `Ref.get` loads on access in the same way, with the target class's `@BatchSize`. The loaded elements' own collections start unloaded in turn.
* **[P]** A load step is one statement and one round trip (5.1's shape, one level per step), reading one snapshot. Each
  step also returns each owner's current root version; if it differs from the version the owner was loaded with, the
  access fails with `StaleAggregate` rather than mixing two states of one aggregate in memory. **[V]** Since 1.1 (D-S4,
  WP16, `docs/wp16/report.md`) only in a session that may write: a read-only session (a GET in the unit of work's
  `Read` mode) takes the current rows and raises nothing, an owner deleted meanwhile giving an empty collection; the
  root's columns stay as loaded. `ConsistentRead` reads in one snapshot, where it cannot happen.
* **[P]** Access needs the session open: after `close`, an access to an unloaded collection fails with `NotLoaded`
  naming the member, as Hibernate's `LazyInitializationException` does. Loading needs no transaction; inside one it
  uses the transaction's connection.
* **[P]** `Session.load(entity, _.lines)` loads a collection ahead of use, with the same chunking, for code that must
  not load later (Q-O13). It is the collection's own `load()`.
* **[V]** (E-O24) The holder is not loaded: hydration calls Property's `unload(loader)` on every owned list and set, and
  the first read or write of any kind, `clear` and `add` included, calls the session's loader, which `fill`s the
  accessed holder and those of the chunk. `isLoaded`, `toString` and registering a listener do not load. A write
  therefore always meets the loaded collection, and the diff (4.3) never mistakes a partial collection for the whole.
  A loader that fails (`StaleAggregate`, `NotLoaded`, `LoadInBatch`) leaves the collection not loaded; the next access
  tries again. `fill` is an ordinary write: observers of the collection hear `Inserted(0, elements)`.
* **[P]** Lists for display are **projections** (7), not entities, as the existing application already does.
* `readOnly = true` on a session or a load skips snapshots; such entities are marked, and `save` refuses them.
  **[V]** for a session (`Database.readOnlySession`, E-O20); per load it is not built.

**[D]** Where an access may not wait (Q-O13). On Node.js an access suspends under JSPI (10.1). It must not suspend
inside `Property.batch`, a listener or the JSON mapper's phase 2, where another request could enter a half-applied
change (10.1.1, Servlet XR-S3). The proposal: such an access fails with `LoadInBatch`, naming the member and where it
was, on every platform alike (10.3), so that the JVM does not accept what Node.js refuses; the code loads the collection
before the batch, by reading it or with `Session.load`. The JSON mapper's merge reads the target's collections in
phase 1, where a load may suspend, so phase 2 only meets loaded ones (XR-O3). **[V]** (E-O24) The check is Property's public `Property.inPropagation` (a batch, a delivery or a derived value's
body). One case to know: `refresh` clears a loaded collection and unloads it inside one batch, so its listeners hear
the removal in a delivery. A listener that reads the collection then (a UI list redrawing itself) gets `LoadInBatch`;
the collection stays not loaded, and the next access outside the delivery loads it, which its listeners hear as an
insertion. Such a listener reads the collection later, or only when `isLoaded`.

### 4.3 Saving

**[P]** (Q-O12) An unloaded collection is not part of the diff: `save` writes nothing for it and deletes nothing
under it. A write to an unloaded collection (`add`, `clear`, `set`) loads it first, so that the diff sees what it
replaced.

```scala
s.save(order)              // one statement; StaleAggregate if the version in the database is not order.version
s.saveAll(orders)          // roots of one type: one statement, all or nothing
```

**[V]** (E-O20) `saveAll` sends the new roots in one statement and the changed ones in another, inside one
transaction where there are both; a stale root makes it write nothing and is named. Phase 1's `save` returns whether
a statement ran, not yet the list of changes described below (P1-F6, open until phase 4). **[V]** (E-O29) Since phase 4 `saveChanges` and `saveAllChanges` return them as `EntityChange`s (`Changes.scala`): kind, entity type, id, place (`Order`, `Order.lines`), root, the instance where it is still in memory, and each property's old and new value in the ORM's JSON form, a list element's move as the pseudo-property `position`; a deleted element's own elements go with it unlisted. `save` and `saveAll` keep their answers.

An aggregate without a snapshot is inserted. If its version is not -1, somebody built it by hand from a key and a
version; `save` refuses that in 1.0 (Q-O3). What `save` does otherwise **[P]**:

1. **Validate** the aggregate (8.3). Violations are thrown before any SQL.
2. **Diff** against the snapshot: for the root and every owned entity, by id, which rows are new, which changed in
   which columns, which are gone, and which list positions moved. A property written to another value and back is
   not a change (Property 14.3: the snapshot strategy). No listener is registered at any time.
3. Nothing changed: no statement, the version stays.
4. **Execute** the aggregate type's save statement with the diff as JSON parameters (5.2).
5. Guard empty: `StaleAggregate`. Otherwise write the new version and the database-generated values into the
   entity and replace the snapshot. Inside a transaction, new snapshots and versions are provisional and are put
   back if the transaction rolls back.

`save` returns the changes it wrote (entity, property, old value, new value). Domain events, an audit trail or an
outbox row are built from that, not from listeners.

**[V]** Lifecycle callbacks (1.1, WP14, D-S3): traits an entity mixes in, one method each (`Callbacks.scala`).
`BeforeSave.beforeSave(inserting)` runs before step 1, on each owned entity the save inserts or changes and then on
the root, last, whenever anything of the aggregate is written; the session finds them with the same diff it then makes
again, so what they set is validated and written, and an unchanged aggregate gets no call and no statement. Only an
aggregate with a `BeforeSave` class (its variants and owned entities included) pays the second diff.
`BeforeDelete.beforeDelete()` runs on the root before `delete`; owned rows go by cascade without a call.
`AfterLoad.afterLoad()` runs after a root or an owned entity is filled from a row (loads, queries, collections on
access, refreshes, read-only sessions), after the snapshot: a column it sets is a change; `@Transient` state is not.
Bulk statements (7.3) call nothing. `Wp14Suite`, G2 line `callbacks:` (`docs/wp14/report.md`).

#### 4.3.1 Updating an aggregate from JSON

**[P]** The optional ORM adapter implements the session side of JSON Mapper XR-J4. The application registers
`.identity[Entity](_.id)`, supplies the caller's access policy and loads the authorised root itself. The proposed
direct-style flow uses the mapper's existing J4 entry points (E-O12).

```scala
val order = s.get[Order](orderId)                 // collections load in phase 1 as the merge reads them (4.2)
val scoped = mapper.withResolver(resolver)       // bound to this caller and session
val change = scoped.prepare(document, order, inputView)
change.orThrow().apply()
s.save(order)
```

1. **Prepare.** The supplied root bypasses the resolver. Reject a mismatched id and require the client's
   expected version for updates. For a create, mark the new root with `ObjectState.New`. Every nested
   identity, including one already held, passes through `EntityResolver`. Authorise each occurrence within
   the tenant. Match owned children within their owner, allow `Resolution.New` only where creation is
   permitted, and refuse foreign children. For a referenced root return an authorised `Resolution.Existing`
   from the session or `Resolution.Refused`. A link update may change the target id. Edits to the target
   aggregate require their own authorised operation.
2. **Resolve in rounds.** Group lookups by mapped type and key within the session. Preserve request order
   and return one answer per position, including duplicates. The mapper checks consistency for repeated
   identities. Each round can add database operations. Count those separately from loading and saving the root.
3. **Apply.** With validation enabled, the mapper checks proposed changes and new objects before mutation.
   Problems or a failed stale check leave the existing graph untouched. Apply once in a synchronous
   `Property.batch`. A listener failure after the writes cannot undo them. Discard the failed unit of work.
4. **Save.** Validate the entire owned aggregate (8.3), diff against its database snapshot and use the
   client's version in the SQL guard. The in-memory stale check and the database version guard cover
   different races. On a failed save discard or refresh the edited graph before reusing it.

**[A]** A dedicated reference SPI is still needed in JSON Mapper (16.4). The adapter must expose a `Ref`'s
identity and optional target, then rebuild it from the resolver's authorised answer. An empty reference writes
`null`, an unresolved one its permitted id, and a loaded one its permitted view through the mapper. Writing
JSON never loads data. A leaf `JsonCodec[Ref[T]]` would bypass resolution and access checks. Until the SPI
exists, use an explicit input model with authorised application lookups for reference changes. Section 10.1
covers asynchronous resolution on Node.js.

**[V]** (E-O29, `docs/phase4/report.md`) Built in `scala-ee-orm-json-mapper`: `OrmJson.configure` registers `id` as the identity of
every entity; `SessionResolver(session, policy)` answers a round with what the target holds, creates where the
`ResolverPolicy` permits it, refuses a foreign child, and finds roots by `Session.findAll`, one statement per class and
round, counted apart (`rounds`, `statements`). Until the mapper's reference SPI exists, `OrmJson.ref[T](accept)` writes a
`Ref` as its id and reads one only where the application accepts it, by default never (P4-F2).

### 4.4 Deleting

`s.delete(order)`: `DELETE … WHERE id = $1 AND version = $2`; the owned rows go through `ON DELETE CASCADE`. A
reference from another aggregate stops it with a foreign-key error, which the mapper reports as `StillReferenced`
with the referencing property, from the constraint's name.

### 4.5 Transactions and locks

```scala
s.transaction:                                        // pins one connection; READ COMMITTED unless told otherwise
  val from = s.get[Account](a, LockWait.Wait)         // FOR NO KEY UPDATE on the root row, then the load
  val to   = s.get[Account](b, lock = true)           // the same (1.0's form)
  from.balance.modify(_ - amount); to.balance.modify(_ + amount)
  s.save(from); s.save(to)
```

* **[P]** A transaction is for exactly three things: several aggregates that must change together, a pessimistic
  lock, and a consistent view across several loads (`isolation = RepeatableRead`).
* **[P]** Every save updates the root row, so a row lock on the root serialises all writers of the aggregate; the
  53 pessimistic locks of the existing application map to `Lock.Update`.
* **[V]** A locking load is **two** statements: the lock on the root, then the graph. As one statement it is wrong at
  READ COMMITTED: after waiting for a writer that bumped the version and deleted a line, PostgreSQL returned the root
  as it was after the wait and the children as they were before it, version 1 with the eight lines of version 0. With
  the lock taken first, the next statement read version 1 with seven lines (E-O3).
* **[V]** Locking queries (1.1, WP15): `query.forUpdate`, `.skipLocked`, `.noWait`, `.lockTimeout(d)` (or
  `.lock(wait)`) with any `where`, `orderBy`, `limit`, `offset`, as a worker's `next ready … order by … limit 1 for
  update skip locked`. Two statements as a locking load: the first locks the root rows (`FOR NO KEY UPDATE OF r`) and
  answers `id:version` in the query's order, the second loads the roots, so that the children read are those after
  the wait. `get(id, wait)` and `find(id, wait)` take the same `LockWait`; `find` with `SkipLocked` answers `None` for a
  held row. Only in a transaction that may write: outside one, in a read-only transaction or session, refused before any
  statement. `NoWait` and a passed `Timeout` are `LockNotAvailable` (SQLSTATE 55P03), and the transaction is
  rollback-only. A root the session holds at an older version than the locked row is `StaleAggregate`.
  `count`, `page` and `distinctOn` refuse a lock. Tested by `Wp15Suite` with four workers: never a job twice
  (`docs/wp15/report.md`).
* **[P]** Only the root row is locked; the aggregate's other tables are not. Every save updates the root row, so the
  root's lock orders the aggregate's writers, and the version check covers the rest. A bulk statement on owned rows
  (`deleteWhere`, `update` of 7.3) does not take the root's lock.
* SQLite has no row locks: a transaction that may write holds the database's write lock from `BEGIN IMMEDIATE`, so no
  other writer holds a row. Every `LockWait` answers the matching rows, `SkipLocked` skips nothing, and the waiting
  happens at the transaction's start (the busy time-out).
* A failed statement marks the transaction rollback-only, so catching the exception cannot commit half of it.
  A lost connection during `COMMIT` is reported as an unknown outcome, distinct from a rollback (as draft 0.1).
* **[V]** Without any lock: of two writers that read version 0, the second waited for the first to commit and
  returned 0.6 ms later with an empty guard and no child change at READ COMMITTED; at REPEATABLE READ it failed
  with `could not serialize access due to concurrent update`. The final state was the first writer's in both cases
  (E-O3).
* `s.retrying(n) { … }` re-runs a load-change-save block on `StaleAggregate`, for blocks without outside effects.
  **[V]** (E-O20); it empties the identity map before another attempt, so that the block starts from the database's
  state, and does not retry inside a transaction.

Outside a transaction, each operation returns its connection to the pool when the statement finishes. The
application can validate and prepare a response without holding a connection. Resolution rounds (4.3.1) may
lease additional connections in sequence.

### 4.6 Errors

`NotFound`, `NotLoaded(path)`, `StaleAggregate(type, id, expected)`, `StillReferenced`, `UniqueViolation(property)`,
`ValidationFailed`, `AggregateDamaged` (5.4), `Unavailable`, `CommitUnknown`. Constraint errors are mapped from
SQLSTATE and constraint name to the property the schema module derived the constraint from (9); the SQL error is
the cause.

---

## 5. One statement per operation

### 5.1 Reading a graph

Drafts 0.2 to 0.4 read a whole graph with this statement; since draft 0.5 (4.2) a load step reads one level, the
roots or one collection for a chunk of owners, in the same shape. The measured whole-graph form remains the evidence
for the shape (table names as in the laboratory schema, tenant predicates left out, 8.1; with a second owned
collection, `lab/bench/read-N.sql`):

```sql
select json_build_array(o.id, o.version::text, o.status, o.note, o.created_at,
         (select json_build_array(c.id, c.version::text, c.name) from customers c where c.id = o.customer_id),
         (select coalesce(json_agg(json_build_array(l.id, l.quantity,
                   (select json_build_array(p.id, p.version::text, p.name, p.price::text)
                      from products p where p.id = l.product_id)) order by l.position), '[]'::json)
            from order_lines l where l.order_id = o.id))::text
from orders o
where o.id = any($1::uuid[])
```

**[P]** One row per root; owned children and resolved references nested as positional JSON arrays in the order the
mapping fixes. The decoder knows that order, so no key names travel. A target that occurs twice (the product of two
lines) arrives twice and is resolved to one instance by the identity map.

* **[V]** One statement reads one snapshot: no `REPEATABLE READ` transaction is needed for a consistent graph, which
  a plan of several statements needs (draft 0.1, section 3).
* **[V]** Cost (E-O4, three series on the same data, `pgbench`, prepared, one client, loopback): this shape 1.2–2.3 ms
  per page of 50 orders with everything attached; three separate statements 0.7–1.9 ms; one JSON array per table
  1.2–2.4 ms; a `UNION ALL` of normalised branches 1.4–3.0 ms. The three statements were faster than the nested shape
  in four of five comparisons, by 0.1 to 0.7 ms, and slower in one, by 0.45 ms; each of their two extra round trips
  costs what the network costs. The order of the single-statement shapes changed between series, so no ranking among
  them is claimed.
* **[P]** A load step for `n` owners is `where l.order_id = any($1::uuid[])`, one JSON array per owner. The
  whole-graph shape above stays available to a query that asks for it (7.3) after 1.0, if a measurement asks for it.

### 5.2 Writing an aggregate

The save statement of `Order`, fixed text for every save of every order:

```sql
with guard as (                                    -- the root: version check and bump, masked column update
  update orders o
     set version = o.version + 1,
         status  = case when x.m ? 'status' then x.status else o.status end,
         note    = case when x.m ? 'note'   then x.note   else o.note   end
    from jsonb_to_recordset($1::jsonb) as x(id uuid, expected int8, m jsonb, status text, note text)
   where o.id = x.id and o.version = x.expected
  returning o.id, o.version
), del as (                                        -- owned rows that left the list
  delete from order_lines l using guard g, jsonb_array_elements_text($2::jsonb) d(id)
   where l.order_id = g.id and l.id = d.id::uuid
  returning 1
), upd as (                                        -- owned rows that changed, moved ones included
  update order_lines l
     set position = case when x.m ? 'position' then x.position else l.position end,
         quantity = case when x.m ? 'quantity' then x.quantity else l.quantity end
    from guard g, jsonb_to_recordset($3::jsonb) as x(id uuid, m jsonb, position int4, quantity int4)
   where l.order_id = g.id and l.id = x.id
  returning 1
), ins as (                                        -- owned rows that are new
  insert into order_lines (id, order_id, position, product_id, quantity)
  select x.id, g.id, x.position, x.product_id, x.quantity
    from guard g, jsonb_to_recordset($4::jsonb) as x(id uuid, position int4, product_id uuid, quantity int4)
  returning 1
)
select (select json_agg(json_build_array(id, version::text)) from guard) as saved,
       (select count(*) from del) as deleted, (select count(*) from upd) as updated, (select count(*) from ins) as inserted
```

What makes this correct, each point run on PostgreSQL 18.6 **[V]** E-O2, E-O5. The statement that was run is this one
without the masks; the masks were run separately (5.3), and the two together are a gate of the first work package:

| Property | Observation |
|---|---|
| All or nothing | A statement is atomic. A failing insert (unknown product) rolled back the guard's version bump as well |
| Stale version | The guard returns no row; every child statement joins the guard and touches nothing; data unchanged |
| Foreign keys in any order | A new aggregate was inserted with the children's statements written before the parent's; keys are checked when the statement ends. A missing parent failed the whole statement |
| Mutual foreign keys | Two rows that reference each other, both `NOT NULL`, went in with one statement |
| Reordering | Deleting position 0, moving 1→0 and 2→1 and inserting a new position 2 worked in one statement, with `unique (order_id, position) deferrable initially immediate`. A non-deferrable unique constraint fails on a swap |
| Forged child id | A line id of another order in the delete list was not deleted: child statements reach only rows of the guarded root |
| Database values | `RETURNING` hands back defaults (`created_at`) in the same round trip |

The statement for a new aggregate has an `insert` in place of the guard; `delete` is a third. So each root type has
three statement texts, whatever changed.

### 5.3 Masked updates

**[P]** Each updated row carries a mask `m` of its changed columns, and every column is assigned through
`case when x.m ? 'col' then x.col else t.col end`. One text serves any subset of columns, so the server prepares one
statement per table instead of one per combination.

**[V]** E-O6: this is not a full-row update in disguise. With a 100 kB out-of-line value in each of 200 rows, an
update of another column reused the stored value (same TOAST chunk id) and wrote 55 kB of WAL; sending the unchanged
value again wrote 41 MB. A masked column keeps heap-only updates: 200 of 200, even when an indexed column is sent with
an equal value; 0 of 200 when the indexed value changes, as it must. An explicit `null` under the mask sets NULL; a
key missing from the mask leaves the column.

### 5.4 An assertion inside the statement

The forged-id case shows a gap: the foreign line was not deleted, but the guard had already bumped the version, and
the statement committed (E-O2, T3b). The same happens whenever the children in the database are not what the
snapshot said although the root version matched, that is, when something wrote a child without the root.

**[V]** (E-O16) With PostgreSQL 19 the statement checks itself: the final `select` compares the three counts with the
lengths of the parameter arrays and wraps the result in `error_on_null(…)`, so a mismatch raises an error and the
whole statement, guard included, is undone; the mapper reports `AggregateDamaged`. The same function makes `saveAll`
all-or-nothing: no root is written unless every guard matched. Run on 19.0: `error_on_null` raises SQLSTATE 22004
(`null_value_not_allowed`); a forged child id undid the whole save, guard included; one stale version of two in a
`saveAll` wrote neither. A stale version answers NULL without an error, so `StaleAggregate` and `AggregateDamaged`
stay apart. 22004 is a generic code: the mapper reads it as `AggregateDamaged` only for its own save statements.

**[V]** (E-O46, 1.2) `error_on_null` is not needed for it. `jsonb_set_lax(…, null, true, 'raise_exception')` raises the
same SQLSTATE for a null value and is as old as PostgreSQL 13, so the statement now ends with `case when <every count
matches> then <the answer> else jsonb_set_lax(…) end`: one text for every supported version, with the same meaning. The
path argument is `array[(select count(*) from guard)::text]`, not a constant, because PostgreSQL evaluates a call with
constant arguments while it plans, inside a `case` too, and would raise in every save. Run on 15 to 19.

**[V]** A form that works on PostgreSQL 18 exists for `saveAll`: lock the roots whose version matches, compare the
count with the input, and let every update depend on that gate; with one stale version of two, neither was written
(E-O2, T7). It needs more text and an extra scan, which was one reason to make 19 the baseline (Q-O4); it is not
built, and since 1.2 not needed either.

### 5.5 What it costs

A save of a root status, two changed lines, one deleted and one inserted line, through pgJDBC 42.7.13 on JDK 25
**[V]** E-O5:

| Form | Round trips | Mean, commit synchronous | Mean, `synchronous_commit` off | Saves/s, 8 connections (sync / off) |
|---|---|---|---|---|
| **One statement** (5.2) | 1 | 338 µs | 205 µs | 19,900 / 34,500 |
| Classic: five statements and `COMMIT` | 6 | 408 µs | 302 µs | 16,900 / 18,600 |
| Five plain statements in one round trip | 1 | 229 µs | 117 µs | 26,300 / 54,500 |

Read honestly:

1. **Against what an ORM does today, one statement wins**: 17 to 32 per cent less time per save on loopback. Loopback
   is the best case for the classic form: with a network round trip of 0.5 ms it needs about 3.3 ms, one statement
   0.7 ms (the loopback figures plus the round trips).
2. **The round trip is the win, not the single statement.** Five plain statements pushed through in one round trip
   are cheaper on the server by about 0.1 ms. That form is not the proposal, because it is atomic only if the driver
   sends one `Sync` for all of them. pgJDBC does that for a multi-statement `execute` (**[V]** E-O5: a failing fifth
   statement undid the first), but node-postgres sends a `Sync` after every pipelined query (**[V]** E-O9), so there
   it needs `BEGIN` and `COMMIT` around it and a guard that raises an error. One statement is atomic on every driver
   by PostgreSQL's own rule. The write plan (which rows, which columns) is kept apart from its execution, so a
   pipelined executor can be added later without touching the model (12).
3. **The plan must be generic.** With a custom plan per execution the save takes 751 µs instead of 209 µs: planning
   four data-modifying subqueries costs half a millisecond. PostgreSQL switches to the generic plan by itself after
   five executions of a prepared statement on a connection (planning time then 0.02 ms, E-O6). Connections should
   live long; whether the mapper sets `plan_cache_mode = force_generic_plan` for its own statements is to be
   measured **[A]**. **[V]** Measured in phase 1 (E-O19): with `auto` the save of a two-level aggregate costs 2.2 ms
   for executions 2 to 6 on a connection and 0.8 ms with the generic plan; afterwards both are equal, and the load steps
   stay cheaper with the generic plan (0.91 against 1.29 ms for a unit of work). The ORM's connections use
   `force_generic_plan` (`JdbcSource`).
4. **JSON parameters are the right carrier.** The same statement fed by arrays through `unnest` was slower: 368–477 µs
   against 209–219 µs.

### 5.6 Limits

| Limit | Consequence |
|---|---|
| A row may be changed once per statement; a second change is silently ignored (**[V]** E-O2, T6) | The diff yields one action per row by construction. `saveAll` refuses a child that moves between two of its roots |
| The parts of one statement do not see each other's changes and run in no defined order | Uniqueness inside an aggregate (positions, a natural key of a child) needs a deferrable constraint; the schema module declares it so (9). A deferrable constraint cannot arbitrate `ON CONFLICT` |
| The generic plan of 5.2 reads all children of the root to find the changed ones (E-O6) | Fine for hundreds of children. For more, the child statements must be driven by primary key; `pg_plan_advice` can pin that (11). Large collections are separate aggregates anyway (3.1) |
| The whole difference travels as JSON text | Megabytes are possible, not sensible; bulk work uses the query language (7) |
| A row lock and the graph cannot come from one statement (**[V]** E-O3, 4.5) | A locking load is two statements inside a transaction |
| The first five executions per connection and statement are planned individually | Avoided: the ORM's connections use `force_generic_plan` (5.5, E-O19) |

---

## 6. The wire format

**[P]** Results are JSON built by PostgreSQL (`json_build_array`), parameters are JSON decoded by PostgreSQL
(`jsonb_to_recordset` with a column list from the mapping). The driver sees text in both directions.

The drivers expose different representations for `bigint`, `numeric`, timestamps, arrays, `bytea` and intervals.
One shared Scala codec owns the conversion between the positional wire format and mapped values. AP0 G2
compares the statement, parameters and result text for identical fixtures across runtimes.

Three rules make it lossless **[V]** E-O2 (T8):

| Type | In JSON | Rule |
|---|---|---|
| `bigint`, `numeric` | A JSON number, which JavaScript cannot hold exactly beyond 2^53 (`9007199254740993`) | The statement casts both to `text` |
| `timestamptz` | ISO 8601 with microseconds, in the session's time zone | Connections start with `TimeZone=UTC` |
| `interval` | `1 day 02:00:00` by default | Connections start with `IntervalStyle=iso_8601`: `P1DT2H` |
| `uuid`, `date`, `time`, `text`, `boolean`, `int4` | String, number or boolean as expected | — |
| `bytea` | `\x…` hex | Decoded from hex |
| Arrays, `jsonb` | JSON arrays; the value itself | — |
| `float8` `NaN`, `Infinity` | Strings | Decoded by type |
| Ranges | Strings in PostgreSQL's notation | Decoded by type |

Input: `jsonb_to_recordset` runs each value through the type's input function; a missing key and an explicit `null`
both give NULL, which is why updates carry a mask (5.3) **[V]** E-O2 (T8b).

**[P]** Evaluate the standalone `scala-ee-json` reader and writer from JSON Mapper J1 as the text layer
(E-O12, AP0 G3). The ORM owns positional decoding, masks and PostgreSQL type conversion. The object mapper,
views, identity resolution and access policy belong in the optional adapter (4.3.1). Keep the wire rules above
regardless of parser choice. Include large integers, exact decimals and nested `jsonb` in the round-trip tests.

---

## 7. The query language

### 7.1 Capturing a query

**[V]** This is the ORM side of Property's Q-P54 proposal; the owner decided that the ORM uses `PropertyPath` (14.2, decision 12). A query parameter names a source in a query.
Building a query constructs no entities, allocates no entity ids and invokes no model getters. Property
supplies the structural model. The ORM owns physical names, ownership, foreign keys, SQL aliases, expressions
and parameters. This revision leaves the sibling projects' decisions unchanged.

```scala
val ordersByCustomerName = s.query[Order]
  .where(o => o.customer.get.get.name.like("A%"))
  .orderBy(o => o.createdAt.desc)

val totals: List[(String, Long)] = s.query[Order]
  .join(o => o.customer)
  .where((o, c) => c.name.like("A%") && o.status === OrderStatus.Open && o.note.isEmpty)
  .groupBy((o, c) => c.name.col)
  .select((o, c) => (c.name.col, count))
  .list
```

`where` and `orderBy` follow the [Property pilot](../../scala-ee-property/pilots/src/main/scala/com/anjunar/scalaee/property/pilots/orm/RefQueries.scala).
The typed join, grouping and tuple projection above are proposed ORM extensions. Here `.col` captures a
path as a typed SQL expression. AP0 G4 checks the resulting row type and the SQL.

1. **Capture.** A single-source reference selector such as `join(o => o.customer)` uses a typed selector
   for `Property[Ref[R]]` and builds a canonical path. Expression lambdas are inline entry points using
   `PathCapture.rooted1` through `rooted4`. Inline operators such as `like`, `===`, `desc` and `col` call
   `PathCapture.path[V]` on their operand. Operators expand before the entry point (Property Q-P62).
   The compiler checks the exact value type and rejects a parameter used as a runtime entity.
2. **Bind.** A `Captured[V]` contains a `PathScope`, a parameter slot and a `PropertyPath[?, V]`. Each
   lambda gets a fresh scope. Bind its slots to the query's ordered sources when adding the clause. The
   first slot of successive clauses denotes the same root. Two slots in a self-join denote distinct sources.
   A correlated subquery may refer to a registered outer scope. Reject any unbound scope or slot.
3. **Compile.** Replace bound slots with stable source indices. Allocate deterministic SQL aliases per
   source and join edge. Bind user values as typed parameters. Reuse a join only for the same source, path,
   join kind and predicates. The statement cache key includes these structural distinctions and excludes
   transient scope identities and parameter values. The current protocol supports up to four parameters per
   lambda. Wider queries need composition or the typed SQL escape in 7.3.

### 7.2 Resolving a path

**[P]** Resolve each canonical path through `PropertyResolver.resolve(path)` against the active mapping.
Its `ResolvedPath` exposes ordered `ResolvedStep` values with the owner type, optional `LogicalProperty` and
reached type. The resolver caches structural resolution per path. The ORM binds it separately to each source
and mapping. For example, a self-join may use the same `User.name` path on both sides.

```scala
// The same structural path that the like operator captures in 7.1.
val customerName: PropertyPath[Order, String] = PropertyPath[Order](_.customer.get.get.name)
val resolved = resolver.resolve(customerName)
```

| Source expression | Structural meaning | ORM interpretation |
|---|---|---|
| `o.status` | Scalar logical property of `Order` | Column of this order source |
| `o.customer` | Value of type `Ref[Customer]` | Foreign key for identity comparisons, reference edge for `join` or `Fetch` |
| `o.customer.get.get.name` | Members `customer`, `get`, `name` | Traverse the mapped reference and select the customer's name |
| `o.lines.each.product` | Member, element, member | Traverse owned rows to a product reference in a query (`exists`, 7.2) |
| `o.lines.each.quantity` | Member, element, scalar | Valid in a collection predicate or projection with explicit row semantics |

Property strips the holder's `get`. Recognise the remaining `PathStep.Member("get")` as a dereference only
when its resolved owner is the ORM's applied `Ref` type. A member with the same spelling on another class
keeps its ordinary meaning. Check the type symbol, never a rendered path string. Property needs no ORM
dependency. Missing `Ref` metadata must fail mapping validation (10.4).

An explicit `join` is an inner join. For optional to-one navigation retain the root with a left join and
apply ordinary SQL null semantics to predicates. Keep tenant restrictions on the joined side in its `ON`
clause (8.1). Require explicit collection semantics such as `exists` or a row join before using a to-many
path in a query. A query join alone never marks a reference or a collection as loaded (4.2).

**[V]** Property's `RefPilot` exercises paths, SQL rendering and an in-memory fetch (E-O11). Draft 0.2's
E-O7 measured a different implementation that constructed aliases. Its PostgreSQL results and timings
remain a baseline. AP0 G4 must establish the new implementation's behaviour and cost.

### 7.3 Query operations **[V]**

| Need (2.2) | Form |
|---|---|
| Whole aggregates | `query[T].where(…).orderBy(…).limit(…).list`, also `one`, `option`, `count`, `exists`; collections load on access (4.2) |
| Rows | `select` of properties and expressions, into tuples or a case class |
| Joins | Explicit, along references, or on any predicate; `exists` over an owned collection |
| Paging | Keyset on a total order by default; offset where a page number is asked for; `count` as a second statement. The cursor comes back from a client, so its values are parameters, and text that no page of the query gave is an `IllegalArgumentException`, a web application's 400, not a failed cast or a database error (E-O45) |
| PostgreSQL itself | Functions and operators as typed expressions (`similarity`, `ilike`, array and `jsonb` operators, `distinct on`, window functions, CTEs) |
| Anything else | `sql"…"` with bound parameters and a typed result, composable with DSL expressions |
| Bulk change | `update[T].set(…).where(…)`, `delete[T].where(…)`: on a root table the version is bumped; loaded instances are not touched and say so by a stale save |

Built in phase 2 (`docs/phase2/report.md`, E-O22): every row of the table except typed forms for `distinct on`, window
functions, CTEs and operators (P2-F4), which `sql"…"` serves, and projections into a case class (P2-F5). A `sql"…"`
refers to the root as `r` and a joined source as `s1`. With a limit the roots are found, ordered and cut before their
rows are built (late rows, P2-F1). Building and compiling a query costs 1 to 3 µs, so compiled queries are not cached
(E-O21). The bulk delete is spelled `deleteWhere[T](o => …)`.

**WP22 (1.1, draft 0.71, `docs/wp22/report.md`).** The language covers what the Anjunar stack still wrote as SQL:
correlated subqueries (`existsIn[B](b => …)`, a predicate whose lambda names the query around it, told apart by a
witness path captured with the condition; `c.ref`), dates and times (`year` to `minute`, `epochSeconds`,
`secondsBetween`, `greatest`, `least`; instants in UTC), tuples up to twelve items, `coalesce` of a non-optional
expression (an aggregate over no rows), the languages of a localized member (`locales`, `translations`,
`inSomeLocale`), `each` in a projection's expressions as joins, `similarity` (`pg_trgm`; SQLite refuses it), literal
text matches (`startsWith`, `endsWith`, `includesText`, with `escape`), and the mapping's foreign keys into a table
(`Database.referencesTo`, `Session.isReferenced`) instead of the catalogue; a server's probes are `Database.ping`
and `DdlManager.tables`. Every form compiles for PostgreSQL and
SQLite (`Wp22Suite`); `union all` and date truncation are not built.

**WP23 (1.1, draft 0.72, `docs/wp23/report.md`).** Code that builds a query's parts before the query, as a search
provider does, writes them as the query's lambdas would, and names no member by a string: `Pred.of[T](t => …)` and
`Sort.of[T](t => …)` are a condition and an order key of a lambda of their own (one clause each), `Sort.all` several
keys of one lambda, `Paths.of[T](_.member)` a member's path at the root, typed by the member, and `Paths.at` a
selector's `PropertyPath` at the root; paths at the root may share a clause. `Paths.named` stays for names that arrive
at run time. The translation editor (WP2) is a `Translations[E]` and names a localized member by a selector too,
`translations.get(_.title, "en")` (`Wp23Suite`, PostgreSQL and SQLite).

---

## 8. Tenant, locale, validation, events

### 8.1 Tenant

**[P]** A tenant-scoped table has a `tenant` column. The session carries the tenant. The compiler constrains
each mapped source, including joined targets, fetches and subqueries, and supplies the tenant on insert.
A typed SQL escape must declare its sources to receive those predicates. The schema module makes every
foreign key between tenant-scoped tables composite, `(tenant, id)`, so a reference across tenants cannot be stored
even by hand-written SQL. Row-level security on top is possible and not in 1.0 (Q-O10).

**[V]** (E-O30, `docs/phase5/report.md` 1) Built as `@TenantScoped` on a root class or a class it extends; the session's
tenant is `SessionScope(tenant = …)` (`db.sessionIn(scope)`). Every table of the aggregate has `tenant text not null` and
a unique key `(tenant, id)`; ownership and references between tenant tables are composite foreign keys. The statement
texts stay fixed: the tenant is a token the session binds as one more parameter, on every insert, load, guard, delete,
lock, query source, join and `exists` source. A tenant-scoped statement in a session without a tenant fails before SQL;
a root saved under another tenant is stale. Open (P5-F3): `Session.rows(sql"…")` cannot declare its sources yet and gets
no tenant condition; its caller writes it.

#### 8.1.1 Spaces of a tenant (2.1)

**[D]** The owner's decisions for an application whose members each have an area of their own on one site
(2026-12-31, E-O51): the separation belongs in the ORM, as the tenant's does; the level is named `space`; its column is
a `uuid`; and reading across the spaces has a mode of its own, for typed queries too.

**[V]** (`docs/spaces/report.md`) A root class, or a class it extends, that is `@SpaceScoped` beside `@TenantScoped`
belongs to a space of its tenant. The entity has no member for it. Everything 8.1 says of the tenant holds for the space
as well, with these rules:

* **Schema.** Every table of the aggregate, the owned ones and the link tables too, has `space uuid not null` and a unique
  key `(tenant, space, id)`. A foreign key between two tables with a space is `(tenant, space, x)`, for ownership,
  references and links: the database refuses a row that names one of another space. A key between a table with a space and one
  without stays `(tenant, x)`, and so does its target, the key `(tenant, id)`. `@Unique` is led by the tenant and the
  space; `@UniqueAcrossSpaces` by the tenant alone; `@UniqueAcrossTenants` by neither.
* **Sessions.** `SessionScope(tenant = …, space = …)`. The space is a second token of the fixed statement texts, on every
  load, guard, delete, lock, query source, join and `exists` source, and written on insert. A statement of such an aggregate
  in a session without a space fails before it is sent. A space without a tenant is no scope. The same value in two tenants
  is two spaces; an application may use one, as the all-zero UUID, for what belongs to the site itself.
* **`sql"…"`.** A declared source is shadowed by the rows of the session's tenant and space (D4). An undeclared one is refused,
  in every session: without a tenant too, where 8.1 lets a statement read every tenant's rows. `execute` never takes one, nor
  does a fragment inside a query that reads a table; and a name with its schema is refused, since it would pass the
  shadow by. A view or a function that hides a table is not seen.
* **Every space.** `SessionScope.everySpace(tenant)` reads across the spaces of one tenant: the space's condition goes, in
  loads, collections, links, queries and declared `sql"…"`; the tenant's stays in every one of them. The session is
  read-only whatever it is asked for, its transactions are read-only for the database too, and it has no live queries. In a
  query `p.space` is the space of a root at a path, to select, compare, group and join by; `Session.spaceOf(root)` tells a
  loaded root's. A session's scope tells which of the three it is: `space`, `everySpace` or neither.
* **Live queries.** A `DataChange` names its space beside its tenant, `ChangeRelay` carries it, and another space's change
  of a table with a space runs nothing. A change of a table without one concerns every space. Where a root without a
  space takes rows with one along (`OnDelete.Cascade`), the change is everybody's.
* **Whole spaces.** `Session.deleteSpace(space)` deletes everything a space of the session's tenant holds, whatever the
  application's features are, in the running transaction or one of its own. The space need not be the session's: the
  transaction that deletes it can also delete the tenant's root it is named by. `Database.spaceRoots` names every root with
  a space, those first that refer to others, for an export (`Session.queryOf`). Where roots refer to each other in a circle,
  one that no required reference names goes first, what refers to it is emptied before, and so are the rows of links and
  owned entities that refer to a root of their own table, since PostgreSQL may look at such a reference before its row has
  gone along with the owner. A row without a space that still refers to one of the roots refuses the deletion.
* **Existing tables.** The planner needs nothing new: a required column with its backfill, then replaced keys, which lock but
  destroy nothing. `SpaceMigration.backfills(id, db, space)` puts the rows there are in one space.
* **A default space.** `@SpaceScoped("00000000-0000-0000-0000-000000000000")` gives the column that value as its default in
  the database. Then a table that has rows gets its space without a backfill, and the application's version before, which
  names no space in its statements, goes on writing: its rows belong to the default space, and its unique values and
  references hold there. So the two versions can take turns on one database, and an application that may still have to go
  back keeps the way open. No session of the ORM uses the default: a statement without a space fails as before.

**[D]** The mode is a scope and not a type of session of its own. A second type would keep `save` out at compile time, but
`Query`, lazy collections and `Ref.get` are bound to `Session`: it would double the API, or hand out the same `Session`
behind it. As a scope it passes through `UnitOfWork`, `OrmFilter` and the integrations without a change, and a write is
refused before SQL.

### 8.2 Locale and translations

**[P]** `@Localized val title = Property("")` is a `jsonb` column with one key per locale. A load reads the session's
locale with a fallback (`coalesce(title ->> $l, title ->> $default)`); a save writes that key
(`title || jsonb_build_object($l, x.title)`). The row count, the single statement and the diff are unchanged; an
expression index per locale serves search. An administrative view of all translations is `MapProperty[Locale,
String]` over the same column. The existing table per entity stays possible as a mapping, at the price of one more
part in each statement (Q-O8).

A locale a query names itself, `n.text.in("de")`, is a literal in the statement, as the index per locale needs it. It
may come from a request, so only letters, digits, `-` and `_` are taken, else an `IllegalArgumentException` (E-O45).

**[V]** (E-O30, `docs/phase5/report.md` 2) Built as described for `String` and `Option[String]` members; the database
names its locales in order (`Database(locales = Seq("de", "en"))`), the session its own (`SessionScope(locale = …)`, by
default the first). A read falls back through the database's locales in order; `None` removes the session's key; a bulk
`update` merges the same way. Open (P5-F4), after 1.0: the expression index per locale and the `MapProperty[Locale,
String]` view.

**[P]** 1.1 (D-I3, 14.7): a read takes the session's exact locale, then `en`, then the language the value has (among several:
the class's `@Localized(fallback = …)`, the database's locales in order, key order), so a value in one language is never
null. `1.0.x` keeps the chain above.

### 8.3 Validation

**[D]** (Validation 9.6, XR-V4) The mapper validates before it writes. **[P]** It does so in `save`, before any SQL,
over exactly the aggregate: the root and what it owns. Its `TraversalPolicy` does not follow a `Ref`, loaded or not:
another aggregate is validated when it is saved. Constraint annotations also feed the schema (`@Required`, lengths)
where they have a column meaning. **[V]** The hook is the SPI `Validator`, called for every root given to `save` or
`saveAll` before the diff; a violation leaves no statement sent (E-O20). **[V]** (E-O29) Scala EE Validation plugs in through
`scala-ee-orm-validation` (`OrmValidation.validator`), with the traversal policy above, which also skips what is not
loaded: validating loads nothing. **[V]** Since 1.1 (F-C4-8, `docs/fc48/report.md`) its value access `OrmValidation.valueAccess` reads an empty `Ref` as absent (`null`; `Some(Ref.empty)` as `None`): `@NotNull`,
with its groups, refuses an empty reference as Hibernate refused a null association, and other constraints pass it.

### 8.4 Events, CDI, transactions

* `save` returns its changes (4.3). The CDI module fires them as events, and after commit through the SPI of Scala EE
  Transaction (CDI N-C6) for transactional observers. Outside a transaction, "after commit" is when the statement
  returns.
* **[P]** CDI produces the session from the request's tenant and locale. The ORM integration opens it in a
  filter or `RequestSetupAction`. Each asynchronous turn restores the request context. Close the session once
  after completion or failure, including timeout and disconnect. Finish or cancel outstanding work first.
* **[P]** `@Transactional` wraps `Session.transaction`, in direct style on every platform (Q-O5). There is no
  asynchronous transaction boundary.
* An outbox row can be written by the save statement itself, as one more part of it: saved and announced atomically,
  without a transaction. After 1.0.

**[V]** (E-O29) Built without Scala EE Transaction: the `Session` itself holds a transaction's changes until its commit and
drops them on rollback, and calls the `SaveObservers` of its `Database`. `scala-ee-orm-cdi` adds `OrmExtension` with
the request-scoped `CurrentSession` (opened on first use, closed with the request context), `@Transactional` and its
interceptor around `Session.transaction`, and `CdiSaveEvents`, which fires `Saved(session, changes)`.
`scala-ee-orm-servlet` adds `OrmFilter`, a session per request, optionally transactional for the synchronous part,
closed after the request or when its asynchronous context completes. The tenant and locale join in phase 5 (P4-F5).

### 8.5 Live queries

**[V]** (1.2, E-O50, `docs/live/report.md`) `db.live { … }` runs its body now, and again after each commit that changed
something of what the body read, until its answer, a `LiveQuery`, is closed:

```scala
val open = db.live:
  val tasks = Session.current.query[Task].where(_.done === false).list
  board.show(tasks)
```

It is an effect over the database, not a kind of query: a body reads whatever it needs, several queries, references and
collections on access, statements of the application's own, and nothing in it says what it depends on. It gives no
difference between two results, for what follows it knows better how to compare: Scala EE WebSocket's live models send
the pages what differs of a model.

#### 8.5.1 What a commit tells

A session notes what it writes, as root tables with the ids of the aggregates; an owned entity counts as its root's. In a
transaction the notes wait for the commit and go with a rollback; outside one, each statement is told once it is over.
Where the outcome is `Unknown` they are told: a run too many is better than one too few. It is the same place that
serves `SaveObservers` (8.4), but those hear of saves only.

| Written with | Told as |
|---|---|
| `save`, `saveAll`, `insert`, `delete`, `forceIncrement` | the ids of the roots; more than 1000 of one table are the whole table |
| `update`, `deleteWhere`, `elements` | the whole table |
| `execute` | the whole of every root's table the text names |
| a delete whose foreign keys cascade to other roots | the whole of their tables |

`Database.onChange` hears each of these as a `DataChange`, on the committing session's thread, and `Database.changed` puts
one in that came from elsewhere. Where nobody listens and no live query is open, the notes are dropped.

#### 8.5.2 What a run reads, and when it runs again

The body gets a read-only session of its own, in the scope of `liveIn`, and that session notes its statements. A read by
id (`get`, `find`, a `Ref`, a collection, a deferred column) is noted as the ids of its roots; every other statement as
the tables of roots that its text names. A change concerns the query when it names one of those ids, or one of those
tables, and is not another tenant's where the table has a tenant, nor another space's where it has a space (8.1.1). So a page that shows one order sleeps through the
changes of all others, and a list runs again for every change of its table, though it may show the same after it. To
tell these apart, the database would have to evaluate each open query's condition for each change; what a run costs is
one indexed query, and the live model behind it sends nothing where nothing differs.

A table's name is searched in the text, not parsed: a name that only looks like a table's costs a run, none is missed.
Views, functions and tables that belong to no described root are not known; `changed` tells of what they hide.

* The body never runs on the caller's thread, and never at the same time as itself. A commit in the middle of a run that
  concerns what the run read is one more run after it, so the last run always began after the last commit.
* After a run the query rests for `LiveSettings.pause` (50 ms): a hundred commits in a row are a few runs. States in
  between are not shown; a body is told how things are, not what happened.
* At most `LiveSettings.atOnce` (4) live queries of a database run at a time, so that open pages do not take the
  connections that requests need. The others wait in line.
* A body that throws is reported (`LiveSettings.report`) and runs again after 1 s, 2 s, up to 30 s, or with the next
  change of what it read before it threw.
* The body only reads: `save` and the bulk statements are refused in it, for a live query that writes what it reads
  would wake itself for ever.

It runs on every target that has a session: on a virtual thread, and on Node.js in a turn that may suspend
(`Waits.startWith`). Its timers do not keep a Node.js process alive.

#### 8.5.3 Several servers

One process hears only its own commits. `ChangeRelay(db, source)` tells the others through PostgreSQL's `LISTEN` and
`NOTIFY`: after a commit it sends the `DataChange` as JSON, tables and ids and no values, and what the others send goes
to `Database.changed`. `JdbcSource` and `NodePgSource` implement the SPI `Notifications` for it, each with one connection
of its own.

**[D]** The message goes after the commit, in a statement of its own, and not inside the transaction, where PostgreSQL would
deliver it with the commit: transactions that `NOTIFY` commit one after the other, a save outside a transaction would
need a second statement, and a commit must not fail for a message. What this costs: a server that
dies between the two leaves the others behind until the next change of the same data, or until it is back, when it tells
them that anything may have changed. A relay whose connection was away tells its own live queries the same.

A message holds less than 8000 bytes: ids that do not fit are left out, and the whole table counts. What is committed
while one is on its way goes out as one. PgBouncer's transaction mode does not carry a `LISTEN`; the source of the
relay's connection has to reach the server. SQLite has one process that writes (14.4), and needs none of this; another
message service takes `onChange`, `DataChange.render`, `DataChange.parse` and `changed`.

With Scala EE Transaction a database that takes part in a global transaction tells its changes after the whole has
committed. A transaction that recovery ends later is told by nobody: call `changed(DataChange.everything)` after it.

---

## 9. Schema

**[P]** The schema is derived from the mapping, as in the existing application (2.2), by a schema module that is the
successor of today's DDL manager:

* tables, columns, types and nullability from the classes (3); foreign keys from `Ref` and from ownership, the latter
  `ON DELETE CASCADE`; deferrable unique constraints for positions (5.6); composite tenant keys (8.1); check
  constraints for enums; indexes on foreign keys and where `@Index` asks;
* **stable ids** (`@SchemaId`) so that a renamed class or member is a rename, not a drop and an add;
* three modes: `validate` (compare, report, change nothing), `apply-safe` (additive changes), `plan` (print the SQL
  for the rest). A build task prints the difference against a database; start-up runs the chosen mode;
* every constraint gets a name the mapper can map back to a property (4.6).

Hand-written migration files, which draft 0.1 chose, remain possible beside it: `validate` then checks that they
produced what the mapping expects (Q-O9).

**[V]** (E-O26, `docs/phase3/report.md`) Built as proposed: `Schema.derive` in the core, `Catalog`, `SchemaDiff` and
`SchemaManager` in the module `scala-ee-orm-schema`, with all three modes, renames of tables and columns by `@SchemaId`
(kept as `scala-ee-orm id=…` comments) and of constraints and indexes by identical definition. Composite tenant keys
come with phase 5 (8.1).

**[V]** (1.1, WP13, `docs/wp13/report.md`) Keys, indexes and sizes the application declares:
* `@Unique` on a member or a class, led by the tenant on a tenant's table; `@UniqueAcrossTenants` for a key without it (a space's: 8.1.1).
* `@Index(name, members*)` on a class for a composite index.
* `@Column(length = n)` and `@Column(precision = p, scale = s)` for `character varying(n)` and `numeric(p,s)`; 1.0's `@Column(name)` stays a constructor of its own (Reflection 1.1 gives annotations built by a secondary constructor an instance; master is on Reflection 1.1.0-SNAPSHOT).
* `@SchemaIds(id, version)` for the stable ids of the columns the ORM's base classes declare.

Default names are PostgreSQL's (`<table>_<columns>_key`, `_idx`), and a duplicate name is refused. A violated key's
name reaches `UniqueViolation` on SQLite too, found in the mapping by the columns. On request, an index the database
has beyond the mapping is no drift: `MigrationOptions.extraIndexes`, `SchemaDiff(…, keepExtraIndexes)`. The planner
widens a sized text or decimal and refuses a narrowing.

---

## 10. Platforms, modules, build

### 10.1 Shared plans and platform-specific I/O

**[D]** (Q-O5, E-O14) One API in direct style on every platform: `Session`, whose operations return their results.
On Node.js this requires a program linked to WebAssembly with JSPI; a program linked to JavaScript gets no database
access. Mapping, query construction, change tracking and result decoding stay synchronous in the shared core;
only the executor waits, on the JVM by blocking a (virtual) thread, on Node.js by suspending under JSPI. Servlet Q-S1
settled the HTTP contracts (E-O13); its `ServerOptions.DirectStyle` serves such requests.

| Target | Proposed execution | Evidence still needed |
|---|---|---|
| JVM (JDK 25) | Direct `Session` over pgJDBC, normally on a virtual thread | The SQL prototypes ran through pgJDBC (E-O5). Test the integrated session |
| GraalVM native image | Same `Session` and generated metadata as on the JVM | Driver, mapping and transaction conformance |
| Node.js on Scala.js linked to WebAssembly with JSPI | The same direct `Session` over node-postgres: the executor awaits the driver's promise (orphan `js.await`) below the request's suspension boundary, also when a collection loads on access (4.2). Servlet's `ServerOptions.DirectStyle` | AP0 G2 with the real driver and request contexts |
| Node.js on Scala.js linked to JavaScript | No database access: the core links (browser models, queries as values), the executor does not | None |

#### 10.1.1 One API

**[D]** (Q-O5) `get[Order]` returns `Order`, `save` returns when the statement has committed, on the JVM, in a native
image and on Node.js with JSPI alike. There is no `AsyncSession` and no second form of `find`, `fetch`, `list`,
`save`, `delete` or transaction control; the example of 1.2 runs unchanged on every target.

* **Request lifetime.** On Node.js a database-backed request runs under Servlet's `ServerOptions.DirectStyle`, in
  which each turn of the exchange may suspend (Servlet 7.1). CDI's request context is unbound while a turn waits and
  bound again when it resumes. Never block the event loop; a program linked to JavaScript cannot reach the executor.
* **Session lifetime.** Serialise work on one session. A transaction pins one client from `BEGIN` through the final
  `COMMIT` or `ROLLBACK`. Roll back on failure. Release or discard the client exactly once. Preserve `CommitUnknown`
  on a lost commit response.
* **Mutation boundary.** Suspend only outside `Property.batch`, listener delivery and mapper phase 2 (Servlet
  XR-S3). Apply decoded changes or returned versions in a synchronous step. Another request must never enter a
  suspended batch.

#### 10.1.2 JSON resolution on Node.js

**[V]** J4's `EntityResolver.resolve` returns `Seq[Resolution]` synchronously. Its reader groups pending
identities into rounds (E-O12). A buffered body does not make an asynchronous lookup synchronous.

**[D]** (Q-O5) The ORM's `EntityResolver` answers a round with one statement through the direct `Session`; on
Node.js it suspends under JSPI inside the mapper's phase 1, between rounds, never in phase 2. The mapper needs no
asynchronous entry point: JSON Mapper R-J13 does not occur, and its A-J10 is no longer needed for 1.0 (XR-O1).
The adapter must not default to accepting unresolved ids.

#### 10.1.3 Direct style on Node.js

**[A]** The executor awaits the driver's promise below the boundary Servlet's engine sets (`Suspension.run`), as
Scala EE JAX-RS's `block` does. Check the link and stack constraints recorded in E-O9, especially JavaScript frames
between the boundary and `js.await`. Test suspension through the servlet, CDI proxies and the synchronous mapper
resolver with concurrent requests (G2). If it fails, Node.js has no database access until it is fixed: there is no
`Future` fallback (Q-O5, R-O9).

**[V]** (E-O28) `scala-ee-orm-node` over node-postgres: the conformance program gives the same 19 lines as on HotSpot and in
a native image, and two interleaved programs both suspend in the driver. Suspension through Servlet's `DirectStyle`, CDI
proxies and the resolver is still to be tested (P4-F1). **[V]** Since 1.1 (WP5, `docs/wp5/report.md`) it is: two requests through
Servlet's direct style, `OrmFilter` and CDI's `CurrentSession`; each wait for the database runs inside `spi.Waits`, where
the filter and the REST provider (`OrmUnitOfWork`) register Servlet's `Suspension` under one key, so CDI's contexts are unbound
while a request waits, through either entry.

### 10.2 Modules

| Module | Platforms | Content |
|---|---|---|
| `scala-ee-orm-api` | JVM, Scala.js | `Entity`, `Root`, reflected `Ref`, `Fetch`, annotations, exceptions. Uses `scala-ee-property` and `scala-ee-property-path`. Browser models need no driver |
| `scala-ee-orm-core` | JVM, Scala.js | Reflection registry and `scala-ee-property-resolution`, query capture, relational mapping, plan compilation, diff, wire codec and session state. No driver |
| `scala-ee-orm-jdbc` | JVM | Direct `Session` over a `DataSource`, transactions |
| `scala-ee-orm-node` | Scala.js on Node.js, WebAssembly with JSPI | The direct `Session` over node-postgres, suspending under JSPI (Q-O5) |
| `scala-ee-orm-schema` | JVM | Schema derivation, comparison, change plans (9) |
| `scala-ee-orm-validator`, `sbt-scala-ee-orm` | Build | Build-time checks (10.4) |
| `scala-ee-orm-cdi`, `-validation` | JVM, Scala.js | Optional request session, `@Transactional`, save events (8.4) and validation hooks (8.3). **[V]** (E-O29) |
| `scala-ee-orm-json-mapper` | JVM, Scala.js | Optional identity registration, resolver, view integration and proposed reference adapter (4.3.1). Depends on the mapper, which remains independent of ORM. **[V]** (E-O29) |
| `scala-ee-orm-servlet` | JVM, Scala.js on Node.js | Optional request setup and cleanup (Servlet XR-S7). The servlet container stays independent of ORM. **[V]** (E-O29) |
| `scala-ee-orm-policy` | JVM, Scala.js | Optional Property Policy adapter (policy XR-PP2): the sharing store and its loader, conditions as predicates and masked expressions, `Ref` as a reference wrapper; since 1.1 `OrmSharingFacts`, the store as a `PolicyFacts` of `scala-ee-property-policy-cdi`. **[V]** (E-O31, `docs/pp4/report.md`, its section 5) |

The execution boundary carries statement text, typed text parameters and text rows. The platform adapter
also owns leasing and transaction control over the application's `DataSource` or `pg.Pool`. The shared core
never waits on a driver. Optional adapters depend on the core, so a browser using the model needs none of them.

### 10.3 What is identical across platforms

**[P]** For fixed ids, clocks, tenant, locale, data and result ordering, compare canonical paths, SQL aliases,
statement text, text parameters, returned JSON and final model state across platforms. Compare failures by
their mapped error and path. Execution scheduling and the direct or asynchronous return type may differ.

### 10.4 Build-time checks

**[P]** `ormValidate`, built like `cdiValidate` (2.3): a forked JVM over the run-time class path builds the mapping
model and reports with stable codes and source positions. Among the checks: a persistent member that is not a
stable `val`; an owned type with two owners; a `Ref` to a class that is no `Root`; an entity that cannot be
constructed without arguments; a type without a column mapping; a hierarchy that is not sealed where a discriminator
is derived; a unique constraint inside an aggregate that is not deferrable. With a database at hand, `ormVerify`
additionally prepares every statement the mapper can emit for every root type (load, insert, save, delete) against
the real schema, so a mapping that does not fit the schema fails the build and not a request.

**[V]** (E-O25, E-O26) Built: `scala-ee-orm-validator` (`OrmValidator`, codes ORM001 to ORM006, ORM101, ORM102) and the
sbt plugin `sbt-scala-ee-orm` (`ormValidate`, `ormVerify`, a forked JVM as in CDI). A `Ref` to a class that is no
`Root` is a compile error (`Ref[T <: Root]`), not a finding; findings name class and member, and since 1.1 (WP4,
`docs/wp4/report.md`) the source position Reflection's generator recorded for it (`file:line:column`, its
`SourcePositions`). `ormVerify` also prepares every load step. The plugin's scripted test (`sbt-scala-ee-orm/src/sbt-test`)
runs the published plugin against the published ORM.

**[V]** (E-O47, 1.2) `ormValidate` runs before the module's tests, `run` and `package` without a setting, on the JVM and on
Scala.js; `ormValidateOn` names them, and `Set.empty` switches it off. `test` stands for all of sbt 2's test tasks, since
its `test` runs only what changed and CI calls `testFull`. A task starts only after the validation has passed. The
validation is cached on the content of its class path, as `cdiValidate` is (`docs/orm-validate/report.md`).

**[P]** Also resolve the applied `Ref[T].get` member and verify its result type for each mapped reference.
Validate `@BatchSize` values and named queries at build time where available. Resolve dynamically
constructed queries before the first statement is sent. A mapping error identifies the root type, rendered
path, failing step and reason, including a non-persistent member or an invalid fetch endpoint. Source-level
capture errors remain compiler diagnostics (7.1).

**[V]** (E-O49, 1.2) `reflectionCheck`, in the CI too, reads the class files of the published libraries, every row, what
Reflection generates included: no `java.lang.reflect`, no class loaded, created or found by its name, no method handle,
no structural type (`project/ReflectionScan.scala`). One use is allowed by name in `build.sbt`: `JdbcSource` finds the
driver of a URL through `ServiceLoader` where `DriverManager` offers none. The sbt plug-in runs in the build and is not
scanned.

---

## 11. PostgreSQL 19 in this design

| Feature | Use | State |
|---|---|---|
| `error_on_null()` (19) | The assertion inside a save; all-or-nothing `saveAll` (5.4), until 1.1; since 1.2 `jsonb_set_lax` (13) in its place | **[V]** E-O16, E-O46: both SQLSTATE 22004 |
| `transaction_timeout` (17) | The server's own end of a transaction with a `timeout` (`docs/uow/design.md` 2.3); on 15 and 16 `statement_timeout` and `idle_in_transaction_session_timeout` in its place | **[V]** E-O46 |
| `INSERT … ON CONFLICT DO SELECT … RETURNING` (19) | `getOrCreate` for aggregates with a natural key (tags, lookup values): one statement, no dummy update. The arbiter must not be deferrable | **[A]** syntax read (E-O1) |
| `WAIT FOR LSN` (19) | Reads from a standby that see the session's own writes: a save returns the WAL position, a later read on the standby waits for it first. It must be a top-level command before anything takes a snapshot or a lock (E-O1). After 1.0 | **[A]** |
| `pg_plan_advice`, `pg_stash_advice` (19) | The mapper's statements have fixed texts and so fixed query ids; a plan can be pinned per id without touching the application, for example primary-key access in the child statements (5.6) | **[A]** |
| Quicker foreign-key checks, `lz4` TOAST by default, aggregation before joins (19) | Nothing to do | — |
| `NOTIFY` wakes only listeners (19) | Cache invalidation and change feeds, after 1.0 | — |
| `COPY TO … (FORMAT json)` (19) | Exports through the same decoder, after 1.0 | — |
| `uuidv7()`, `RETURNING old/new`, virtual generated columns, temporal constraints (18) | Keys created in SQL; old values for the change record; `@Generated`; validity periods later | — |
| Data-modifying CTEs, `jsonb_to_recordset`, `json_build_array`, deferrable constraints (long-standing) | The core (5) | **[V]** on 18.6 |

**[D]** Baseline since 1.2: PostgreSQL 15, the oldest version its community still supports (Q-O4; `docs/pg15/report.md`,
E-O46). 1.0 and 1.1 need 19, for the assertion alone. A source checks the server of its first connection and refuses an
older one by name (`spi.PostgresVersion`). The suites run on every version from 15 to 19 in CI.

---

## 12. Alternatives considered

| Alternative | Why not |
|---|---|
| Stay on Hibernate | No Scala.js; proxies and bytecode enhancement against the family's rules; it is what is being left |
| Draft 0.1: a transaction per operation, plans of several statements, lazy handles, `merge`, driver codecs | Appendix A |
| A thin SQL library without a mapper | The existing application has 45 owned collections and 38 entity graphs (2.2); it needs graph loads and aggregate saves |
| Pipelined plain statements as the write primitive | Cheaper on the server (5.5), but atomic only with the driver's help, and that help differs between pgJDBC and node-postgres. Kept open as a second executor behind the same write plan |
| State-based save: upsert the whole aggregate, delete what is missing | No snapshot and idempotent, but it sends and compares every row at every save and loses the record of what changed. It remains the natural form for an aggregate without a snapshot (Q-O3) |
| Dirty tracking by listeners (Property 14.3) | A subscription per property to register and dispose, for a result the diff gives at save time in one pass over one aggregate |
| Alias instances from draft 0.2 (E-O7) | Constructing aliases runs model constructors and allows accidental reads of initial values. Path capture checks uses of the parameter during compilation (7.1) |
| A generated query metamodel | Property already supplies the structural descriptor, path macros and resolver. The ORM needs only the relational mapping (7.2) |
| An `AsyncSession` with `Future` on Node.js beside the direct `Session` | Two forms of every operation, and an asynchronous entry point the JSON mapper would need (R-J13). Rejected by the owner for WebAssembly with JSPI, as Servlet and JAX-RS do (Q-O5) |
| No session, snapshots only | Two instances of one aggregate in one request drift apart; the guard catches it, but late |
| Binary protocol with typed codecs | Possibly faster to decode on the JVM; two codec sets, and no byte-identical conformance. To be measured in the first work package before it is closed for good |
| Arrays instead of JSON as parameters | Measured slower (5.5) |

---

## 13. Risks and assumptions

| Id | Assumption | Gate |
|---|---|---|
| A-O1 | On PostgreSQL 19, `error_on_null` in the final `select` undoes the whole statement and raises a recognisable SQLSTATE | **[V]** E-O16: 22004, everything undone |
| A-O2 | PostgreSQL 19 behaves as 18.6 did in E-O2 to E-O6 | AP0 G1 |
| A-O3 | Direct style survives the complete servlet, CDI, mapper and node-postgres call chain on Wasm with JSPI | AP0 G2 |
| A-O4 | pgJDBC works in a native image with this usage | AP0 G2 |
| A-O5 | Generated metadata for the ORM's real `Ref[T]` and mapped entities resolves across target builds. Property's pilot establishes the mechanism only (E-O11) | AP0 G2, G4 |
| A-O6 | Property's collection holders are implemented (E-O11). The ORM must preserve holder identity, ordering and snapshot semantics across load, edit and save | AP0 G2 |
| A-O7 | Decoding JSON is not the bottleneck on the JVM | **[V]** for the client (E-O23, E-O27): 70 % of the page time is waiting for statements; the server's JSON building is the cost (83 against 56 µs per load step) |
| A-O8 | The nested read shape holds for graphs four levels deep and pages of hundreds of roots | AP0 G3 |
| A-O9 | Suspension under JSPI preserves session ownership, transaction outcome and request isolation on Node.js | AP0 G2, G5 |
| A-O10 | A reference adapter and a resolver that suspends between rounds preserve the mapper's identity, access and validation rules | AP0 G5 |

| Id | Risk | Answer |
|---|---|---|
| R-O1 | Owned collections of the existing model are too large to load whole | Q-O7 answered with loading on access; how it fits 3.1 is Q-O12. This is modelling work, not mapper work: whether a collection is owned or a separate root with a `Ref` back is a property of the model classes, so it can be set per collection when the owner names them, without a change of the ORM |
| R-O2 | The proposal reopens three points the owner had set | Section 14; each can be decided separately |
| R-O3 | A synchronous resolver needs database access on Node.js | Answered by Q-O5: it suspends under JSPI (10.1.2) |
| R-O4 | One large statement is harder to read than five small ones | The mapper prints the plan in words beside the SQL; fixed texts make `pg_stat_statements` readable per root type |
| R-O5 | The timings of this document are noisy | Nothing here is a budget; AP0 G3 measures on a quiet machine with a network hop |
| R-O6 | Code that relies on flush at commit will silently not save | Development mode reports unsaved changes when a session closes (4.1) |
| R-O7 | A self-join or nested query binds a valid path to the wrong source | Bind scope and slot before caching. Test equal paths on different sources and outer references (7.1, G4) |
| R-O8 | A suspended request leaks a session or a partially applied change into another request | Per-request ownership, explicit context restoration and synchronous mutation boundaries (10.1, G5) |
| R-O10 | Loading on access reintroduces Hibernate's N+1 pattern where a loop touches a collection per owner (Q-O12) | `@BatchSize` (4.2); the development mode reports load steps per request beside the statement count |
| R-O9 | JSPI is required on Node.js (Q-O5): a runtime without it, or a JavaScript-linked program, has no database access; and a fault in suspension has no fallback | Node.js 26 has JSPI; Servlet and JAX-RS depend on it already. G2 tests it early |

---

## 14. Questions for the owner

The owner decided on 8 December 2026 (E-O14): "alle wie empfohlen, JSPI". To Q-O7 he answered: "Eine Collection
sollte immer 0 sein, bis man drauf zugreift. dann sollte es wie bei hibernate eine annoation geben wo ich die chunk
größe angeben kann": every collection empty until it is accessed, then loaded in chunks whose size an annotation sets,
as Hibernate's `@BatchSize`. That reopens what Q-O2 and 3.1 decided; Q-O12 asks how.

| Id | Question | Decision |
|---|---|---|
| Q-O1 | Drop the third Property state? | **[D]** Yes. Ids at construction, `Ref.empty`, `Option` for nullable columns, `@Generated` for database values. It also removes a change request against Property 4.5 |
| Q-O2 | Fetch plans and `Session.fetch` instead of `relation.load()`? | **Withdrawn** by Q-O12 (draft 0.5): loading on access. Draft 0.4 had: Yes. "Load more later" stays possible, in one statement, without a handle bound to a transaction |
| Q-O3 | `save` on a carried snapshot instead of `merge`? And should an aggregate without a snapshot but with a version be saveable (state-based)? | **[D]** Yes to the first; no to the second in 1.0 |
| Q-O4 | PostgreSQL 19 as the baseline? | **[D]** Yes for 1.0 and 1.1; the 18 path (5.4) is not built. **Changed** for 1.2 by the owner on 2026-12-22: PostgreSQL 15 to 19, first package of the roadmap's first phase (11, E-O46) |
| Q-O5 | Must Node.js require WebAssembly with JSPI for direct style? | **[D]** Yes: one direct-style `Session` everywhere, no `AsyncSession` (10.1). The consequence for the JSON mapper is XR-O1 |
| Q-O6 | Base traits `Entity` and `Root`, or annotations only with the snapshot in the session? | **[D]** Traits |
| Q-O7 | Which owned collections of the existing model are large? | **[D]** Answered differently: no collection is loaded with its owner; it loads on access, in chunks set by an annotation (4.2) |
| Q-O12 | Lazy collections on access (Q-O7's answer) against fetch plans (Q-O2), whole aggregates (3.1 rule 1) and no lazy loading (1.4)? | **[D]** (b): loading on access only, like Hibernate, with a chunk annotation; fetch plans withdrawn (E-O15). Consequences: XR-O2 to Property (an unloaded state for collection holders); `save` skips unloaded collections (4.3); a load step per accessed collection (decision 2); an open session for access (4.2); on Node.js only with WebAssembly and JSPI (Q-O5, R-O9) |
| Q-O13 | An access that would load inside `Property.batch`, a listener or the mapper's phase 2? | **[D]** As recommended (E-O15): fail with `LoadInBatch` on every platform, and load before (`Session.load`, or a read before the batch). Since draft 0.10 through `Property.inPropagation`; a listener that reads a collection while `refresh` delivers its removal gets `LoadInBatch` (4.2, E-O24). Alternative: allow it on the JVM and refuse it only on Node.js, which makes the platforms differ (10.3) |
| Q-O14 | The details of loading on access | **[D]** As recommended (E-O15), the default 1: `@BatchSize(n)` with Hibernate's meaning, the collection of up to `n` owners per statement (not `n` elements of one collection); `Session.defaultBatchSize` 1, as in Hibernate, or larger; `Ref.get` loads on access too, with the target class's `@BatchSize`, as Hibernate's lazy to-one does |
| Q-O15 | Does the ORM set the other side of a connection itself, through Property (the old mapper did it for the application's 44 `mappedBy` relations; Q-J1 of the mapper chose (b), no inverse members)? | **[D]** (2026-12-08, on a decision card: "@Owner-Feld im Kind, in 1.1"): not in 1.0. In 1.1 an owned entity may declare its owner with `@Owner`, a member set at once when the entity is added to or removed from a collection of its owner, through a synchronous hook in Property 1.1 (XR-O5); the mapper never merges it (XR-O6). Design in 14.3. Inverse collections across aggregates (`user.posts` for `post.author`) stay queries |
| Q-O16 | The owner (2026-12-08): "Wir brauchen neben Postgres auch SQLite". In 1.0 or later, and how? | **[D]** (b) (2026-12-08, on a decision card: "Nahtstelle in 1.0, SQLite in 1.1"): the dialect seam in 1.0, built in draft 0.20 (14.4): no public API names PostgreSQL but `sql"…"`, `Session.rows` and `DatabaseError.sqlState`, which are the database's by nature. SQLite as the module `scala-ee-orm-sqlite` in 1.1 on the JVM, on Node.js (`node:sqlite`) and in the native image, the browser after it |
| Q-O17 | The owner (2026-12-08): "wir wollen mit dem ORM auch den Browser unterstüzen". How? | **[D]** points 1 to 5 and 7 as recommended (14.5): a Web Worker on sqlite-wasm's synchronous API, OPFS (`opfs-sahpool`), one tab, the current four browsers, JavaScript first, no synchronisation. Point 6, schema changes: the ORM DDL manager in 1.1 (14.6) |
| Q-O8 | Translations as a `jsonb` column, or a table per entity as today? | **[D]** `jsonb` |
| Q-O9 | Schema from the mapping with stable ids, or migration files? | **[D]** From the mapping; files stay possible beside `validate` |
| Q-O10 | Composite tenant keys; row-level security as well? | **[D]** Composite keys in 1.0; row-level security later |
| Q-O11 | An entity cache in 1.0? | **[D]** No. An explicit cache for reference data later; the JSON row is its natural value |

### 14.1 Requests to sibling projects

**XR-O2, to Scala EE Property** (Q-O12): **approved by the owner (14.2, decision 1).** A collection holder (`ListProperty`, `SetProperty`, `MapProperty`) with a
state "not loaded" and a loader the ORM sets: the first read or write calls the loader, which fills the holder
without events (as hydration, Property 14.2), then the operation proceeds; `isLoaded` tells the state. The ORM also
needs to know whether the holder is inside a batch or a listener (Q-O13). **Delivered** in Property 1.0.0-SNAPSHOT
(Property 7.9: `isLoaded`, `load()`, `unload(loader)`, `fill`, `Property.inPropagation`) and **used since draft 0.10**
(E-O24). AP0's stand-in (E-O17: the state beside the holder, `holder.loaded`, a write to an unloaded holder refused, a
read of `internal.Context`) is removed.

**XR-O3, to Scala EE JSON Mapper** (Q-O12): **approved (14.2, decision 3).** `write` reads only what the view selects, so a view without a collection
loads nothing; phase 1 of a merge reads every target collection the document names, so that loads happen there and
never in phase 2 (4.2). Asked: confirm both as rules, and that a resolver round may meet a target whose collections
are unloaded. Not sent.

**XR-O1, to Scala EE JSON Mapper** (Q-O5): **approved (14.2, decision 2).** With direct style on Node.js the ORM's resolver suspends under JSPI
inside phase 1, between rounds. The mapper keeps its synchronous `EntityResolver`; no asynchronous `prepare` is
needed for 1.0. Asked: close R-J13 as not occurring and record A-J10 as not needed for 1.0, and state in 9.4 that a
resolver may suspend between rounds but never in phase 2. Nothing in the mapper's code changes. Not sent; the
coordinator passes it on.

**XR-O4, to Scala EE JSON Mapper** (4.3.1, P4-F2): the reference SPI of the mapper's 16.4. **[D] After 1.0, in the mapper's 1.1**
(the owner, 2026-12-08, on a decision card: "Nach 1.0, im Mapper 1.1"; 14.2 point 13). The ORM's 1.0 writes references as
ids and reads none; endpoints that set references wait for the mapper's 1.1. The request as written stands for that version. A reference is a value that names another aggregate's root (`Ref[T]`); it is neither a nested object the
mapper merges into nor a leaf a codec decodes, because reading one must pass the resolver and its authorisation. Asked:

1. **A reference adapter**, registered on the builder (`builder.reference(adapter)`), for a type constructor
   (`Ref[_]`), with: the declared target class of a position (`Ref[Customer]` → `Customer`); `id(ref): Option[Any]`
   (`None` for an empty reference); `loaded(ref): Option[AnyRef]`, the target only if it is in memory (`Ref.isLoaded`),
   never loading; `empty`, `of(target)` and `unresolved(id)` to build one.
2. **Writing**: an empty reference writes `null`; one whose target is not in memory writes `{"id": …}` (the identity's
   form, 6.8); a loaded one writes its target through the view's subview at that position, and the identity only where
   the view selects nothing below it. Writing never loads (8.1).
3. **Reading**: `null` gives `empty`; an object with an identity becomes a `ReferenceRequest` at the reference's position
   (`declared` the target class, `held` the current target if loaded, `owner` and `property` as for an object) in the same
   rounds as objects; `Existing(root)` gives `of(root)`; `Refused` is the problem `reference-refused`; `New` is the
   problem `reference-not-found`, never a created target. A document never merges into the target through a reference:
   fields beside the identity are ignored with a note, or refused under strict input rules.
4. **Change tracking and planning**: a reference's change is one planned write of the reference value, compared by
   identity (`id`), so that `{"id": same}` is no change.
5. **Schema export**: a reference is `oneOf [null, {id}]`, or the target's schema at a position the view expands.

Needed for the ORM's 1.0: **no**. It is additive in the mapper (a new builder method and a new position kind); until it
exists `OrmJson.ref` writes ids and reads none, and applications change references through explicit input models. It is
needed before the application's JSON endpoints that set references (most of its 156 `@ManyToOne`, E-O8) move over, so
the pilot (phase 5) records which of its endpoints wait for it.

**XR-O5, to Scala EE Property** (Q-O15, 14.3): **[D] for Property 1.1**; nothing in Property 1.0 changes. A synchronous
hook on the mutations of a collection holder (`ListProperty`, `SetProperty`, and a holder of an owned to-one entity),
which the ORM registers once per holder, as it sets the loader of 7.9. Asked:

1. **When.** Inside the mutating call, after the holder's content changed and before its listeners are queued, also
   inside `Property.batch` and inside a listener: the owner field is right the moment `add` returns, not at the next
   delivery.
2. **What.** The elements that entered and the elements that left, for every mutation: `add`, `insert`, `remove`,
   `update` by index, `setAll`, `clear`, `retain`, and a set's replacements; a moved element of a list is neither.
3. **Not for hydration.** `fill` and the loader's filling (Property 14.2, 7.9) do not call it; the ORM sets the owner
   itself while it hydrates.
4. **Its own writes.** The hook writes one scalar property of each element (its `@Owner` member). That write is an
   ordinary write: its listeners are notified as usual, and it must not count as a load or as a write that
   `inPropagation` refuses.
5. **Cost.** Nothing for a holder without a hook (B-P budgets unchanged).

**XR-O6, to Scala EE JSON Mapper** (Q-O15, the mapper's Q-J1): **[D] for the mapper's 1.1**; nothing in the mapper's
1.0 changes. Q-J1 stays (b) for 1.0 and becomes (b) with (a′), the way back from a contained child to its owner, in
1.1. Asked: a member the ORM marks as an owner pointer (through the ORM's JSON module, as `OrmJson.ref` marks
references) is never read from a document and never merged; writing it gives nothing by default, or the owner's
identity where a view selects it, never the owner as a nested object, so that an owner and its children form no
cycle in a document (the mapper's 8.5). A document that sets it is refused under strict input rules and ignored with
a note otherwise.

### 14.2 The owner's decisions on the ORM's open points (E-O22)

On 8 December 2026 the coordinator put twelve points to the owner; he answered "alles wie empfohlen":

| # | Point | Decision |
|---|---|---|
| 1 | XR-O2, the unloaded state of Property's collection holders | Approved; the session working on Property core builds it. The ORM keeps its stand-in (`Session.load`, `holder.loaded`) until it is in Property 1.0.0-SNAPSHOT, then switches. **Done** (E-O24): delivered, the ORM switched |
| 2 | XR-O1 to the JSON mapper | Approved; the mapper's session records it. The ORM does not edit the mapper |
| 3 | XR-O3 to the JSON mapper | Approved, as 2 |
| 4 | Release order | The ORM (and Property's policy module) may follow the family's first joint release |
| 5 | Policy questions Q-PP5, Q-PP7 to Q-PP10, Q-PP12 | As built; recorded in the policy module's PP5 |
| 6 | Policy budgets B-PP1 to B-PP4 | As proposed; recorded in PP5 |
| 7 | G3 | Fetch Hibernate 7.4 into the local Coursier cache and compare on loopback, pinned, under LOADRUN.lock; the missing network hop is stated with the result |
| 8 | Node.js driver | npm `pg` installed locally into the project (`node_modules`, not committed), not globally |
| 9 | Pilot (phase 5) | A copy of one bounded context under `pilot/` plus a patch; the application's repository stays untouched |
| 10 | Version | No local 1.0.0; 1.0.0-SNAPSHOT until the joint release |
| 11 | Stray folders `C:\tmp_bindings`, `C:\tmp_startup-errors` | To be deleted after a check; they did not exist (checked on C:, D:, under IdeaProjects and Git's root) |
| 12 | Property Q-P54 | The ORM uses `PropertyPath` (7.1, 7.2) |
| 13 | XR-O4, the mapper's reference SPI (14.1) | After 1.0, in the mapper's 1.1: the ORM's 1.0 writes `Ref`s as ids and reads none; endpoints that set references wait for it. Decided on a decision card the same day ("Nach 1.0, im Mapper 1.1"), not with the list above |
| 14 | Q-O15, the other side of a connection (14.3) | Not in 1.0. In 1.1 an owned entity may declare its owner with `@Owner`, set at once on add and remove through a hook in Property 1.1 (XR-O5); the mapper never merges it (XR-O6). Decided on a decision card the same day ("@Owner-Feld im Kind, in 1.1") |
| 15 | Q-O16, SQLite beside PostgreSQL (14.4) | (b): the dialect seam in 1.0, built in draft 0.20; SQLite as a module in 1.1. Decided on a decision card the same day ("Nahtstelle in 1.0, SQLite in 1.1") |
| 16 | Q-O17, the ORM in the browser (14.5) | Points 1 to 5 and 7 as recommended ("jupp"); point 6: the ORM DDL manager (14.6) |
| 17 | The ORM DDL manager (14.6) | In 1.1 with SQLite and the browser, for both databases; ORM 1.0 keeps `validate`, `apply-safe` and `plan` for PostgreSQL. Decided on a decision card ("In 1.1 mit SQLite/Browser"). The Scala hook per revision: yes ("oh ja", 2026-12-08), built with the other remaining items |


### 14.3 The owner pointer of 1.1 (Q-O15, design sketch)

**[D]** for 1.1, **[P]** in its details. An owned entity names its owner:

```scala
class OrderLine extends Entity:
  @Owner val order = Property[Option[Order]](None)   // set by the ORM; Some(order) while the line is in order.lines
  val quantity      = Property(1)
```

* **What it may point at.** The owner type of the collection that holds the class (3.1 rule 2: exactly one), which is
  the root or an owned entity above it. `@Owner` on a member of another type, on a root, or on a class held by two
  collections is a `MappingException` at startup, reported by `ormValidate`. It is never a `Ref`: references between
  aggregates keep no other side (3.1 rule 3); "the posts of a user" stays a query.
* **Lists and sets.** Adding an element to an owned `ListProperty` or `SetProperty` sets its `@Owner` to
  `Some(owner)`; removing it (`remove`, `clear`, `setAll` without it) sets `None`. A move within the list changes
  nothing. Through XR-O5 this happens inside the mutating call, so code and listeners see it at once, also in a batch.
* **To-one owned entities** (`Property[Option[Shipment]]`, 3.1): setting `Some(s)` sets `s`'s owner, replacing it sets
  the previous one's to `None`.
* **Loading.** An unloaded collection (4.2) holds no elements in memory, so there is nothing to set; when it loads, the
  session sets the owner while it hydrates each element (`fill`, no events, as the rest of hydration). Setting an owner
  never reads a collection, so it never loads and never meets `LoadInBatch` (Q-O13). A mutation of an unloaded
  collection loads it first, as today (Property 7.9), then the hook runs.
* **Saving.** The member is no column: the foreign key to the owner is the owned row's parent column, which the save
  writes from containment as today (4.3). The snapshot (3.3) and the diff do not hold it, and a `PropertyChange` never
  names it. A save checks that every `@Owner` it meets points at the entity that holds it and refuses an application's
  write that contradicts containment (`IllegalStateException` before any SQL), since the field is the ORM's.
* **Moving.** Within one aggregate, removing a child from one owner and adding it to another sets the owner twice; the
  save writes the row's new parent column (a delete and an insert where the owner types differ, 3.1 rule 2).
* **Queries.** `@Owner` is not a query path in 1.1; a child's way to its owner in SQL stays the parent column. A path
  through it may follow.
* **JSON.** The mapper writes nothing for it by default and never reads it (XR-O6).
* **Platforms.** The hook is synchronous Property code; the JVM, the native image and WebAssembly behave alike (G2).

The migration of the application's 44 `mappedBy` relations: the inverse side of an owned `@OneToMany` becomes
`@Owner` in the child; an inverse collection across aggregates (`@OneToMany(mappedBy)` on a `@ManyToOne` that becomes
a `Ref`) becomes a query.


### 14.4 SQLite beside PostgreSQL (Q-O16, analysis)

**[D]** (b): the seam in 1.0, SQLite in 1.1 (the owner, 2026-12-08, 14.2 point 15). The owner asked on 2026-12-08 for
SQLite beside PostgreSQL; this section is the analysis, and the seam below is built (draft 0.20). SQLite itself is not.
**[V]** Draft 0.22: SQLite on the JVM is built (`docs/sqlite/report.md`, E-O37): the modules `scala-ee-orm-sqlite`
(the dialect; JVM and Scala.js) and `scala-ee-orm-sqlite-jdbc`; the SPI's writes widened to checked steps
(`AggregateStatements.insertSteps` and `updateSteps`, `WriteStep`, `WriteCheck`), the query compiler's dialect leaves
(`SqlQueryCompiler`), `Compiled.countRows`. Draft 0.23: Node.js over `node:sqlite` (`scala-ee-orm-sqlite-node`), linked to plain
JavaScript, since the driver is synchronous and the session needs no suspension; G2's SQLite row: the conformance
program in SQLite on the JVM, in the native image (sqlite-jdbc's JNI library works there) and on Node.js, equal to
`conformance/golden-sqlite.txt`, which differs from PostgreSQL's golden file only in the statement counts of the two
saves (4 and 10 steps instead of 1). The schema module (the ORM DDL manager, 14.6) and the browser follow.

**What the design leans on, and what SQLite has.** The ORM's statements are PostgreSQL text throughout
(`Statements`, `QueryCompiler`, the schema module, the policy's conditions); the public API is not.

| Used now | Where | SQLite (3.45 or later) | Consequence |
|---|---|---|---|
| One statement per save: data-modifying CTEs (`with i_root as (insert … returning …), d_0 as (delete …)`) | 5.2, 5.3 | `RETURNING` (3.35), but a CTE may only select | The save becomes one transaction of several statements (`BEGIN IMMEDIATE`, the statements of 5.2 in order, `COMMIT`). The rule "one round trip" loses its reason: the database is in the process, a statement costs microseconds, not a round trip |
| The assertion, SQLSTATE 22004 | 5.4 | No such function; `RAISE` only in triggers | The session compares each statement's `changes()` with the diff's count and rolls back on a difference: the same guarantee (`AggregateDamaged`, `StaleAggregate`), checked in the client between statements of one transaction |
| Optimistic versions | 3.3, 4.5 | `update … where version = ?` as everywhere | Unchanged |
| Locking load `for no key update` | 4.5 | No row locks; one writer per database | `BEGIN IMMEDIATE` takes the database's write lock. `SQLITE_BUSY` becomes a retryable failure (`retrying`) |
| Rows as JSON (`json_build_array`, `::text`) | 5.1, 6 | `json_array`, `json_object`, `json_group_array` (JSON1, built in) | Same row format: the codecs, the hydration and `RowReader` stay |
| Parameters as JSON: `jsonb_to_recordset($1::jsonb)`, `= any($1::uuid[])` | 5.1, 5.2, 4.2 | `json_each(?)` with `->>` per column; row values | Same parameters; each statement reads them differently |
| `uuid`, `timestamptz`, `numeric`, `int8`, `bool`, arrays (`text[]`) | 3.4, 6 | No such types: `text` (UUIDs, ISO instants in UTC with a fixed width so they sort), `integer`, `text` for `numeric` (exact, but compared as text), arrays as JSON text; `STRICT` tables | Codecs get a column type per dialect. A comparison of `numeric` in a query needs care (`decimal` is not built in) |
| `jsonb` columns, `@Localized` (`->>`, `\|\|`, `-`, `jsonb_build_object`, `?`) | 3.4, 8.2, 5.3 | `->>`, `json_set`, `json_remove`, `json_type(m, '$.c') is not null` | A small rewrite of the localized reads and writes and of the update masks |
| Deferred foreign keys, `on delete cascade` | 5.2, 4.4 | Supported, but off unless `PRAGMA foreign_keys = on` per connection | Every connection gets the pragma; `ormVerify` checks it |
| Composite tenant keys | 8.1 | Supported | Unchanged |
| Keyset paging with row values | 7.3 | Row values since 3.15 | Unchanged |
| `ilike`, `similar to`, functions of the query language | 7 | `like` is case-insensitive for ASCII only; other names | The query compiler's leaves per dialect; a few operators may be refused on SQLite (a clear error at capture) |
| `plan_cache_mode = force_generic_plan` | 5.5 | Prepared statements as they are | Not needed |
| `SQLSTATE`s (23503, 23505, 22004, 40001) | 4.6 | Extended result codes (`SQLITE_CONSTRAINT_FOREIGNKEY`, `…_UNIQUE`, `SQLITE_BUSY`) | The dialect maps them to the same exceptions; `DatabaseError.sqlState` carries the code's name |
| Schema from the mapping, `ormValidate`, `ormVerify` (`information_schema`, `pg_catalog`) | 9 | `pragma table_info`, `foreign_key_list`, `index_list`; `ALTER TABLE` is limited | Its own catalogue reader; changes beyond adding columns are a table rebuild (later) |
| The policy's conditions as SQL (`scala-ee-orm-policy`) | 10.2 | The same expressions in SQLite's functions | Its own renderer |
| Row-level security (Q-O10, later) | 8.1 | None | Not offered on SQLite |

**Drivers.**

| Platform | Driver | Note |
|---|---|---|
| JVM | `org.xerial:sqlite-jdbc` (JDBC; native libraries in its JAR) | From Maven Central into the Coursier cache, as Hibernate for G3; nothing installed |
| Native image | The same | It ships its own native-image configuration; to be proved in G2 (R: the JNI library) |
| Node.js (WebAssembly with JSPI) | `node:sqlite`, built into Node.js (22.5 or later; this machine has 26.4) | Nothing to install. Its API is synchronous: the session needs no suspension at all on this path |
| Browser | `@sqlite.org/sqlite-wasm` with OPFS for persistence | An npm package (to ask). It would give the browser the ORM: the same aggregates and queries in an offline client. A target of its own after the others |

**The dialect SPI as built in 1.0** (`spi.Dialect`, beside `ConnectionSource`; draft 0.20):

```scala
trait Dialect:
  def name: String                                                  // "postgresql"; "sqlite" in 1.1
  def statements(root: EntityMapping, locales: Seq[String]): AggregateStatements  // load, load steps, insert, update, delete, lock
  def compiler(root: EntityMapping, locales: Seq[String]): QueryCompiler          // the query language of 7
  def bind(sql: String, params: Int): (String, Boolean, Boolean)    // the tenant and locale tokens as parameters (8.1, 8.2)
  def placeholder(i: Int): String                                   // a sql"…" argument
  def rowsAsJson(select: String): String                            // Session.rows
  def ids(ids: Iterable[UUID]): String                              // the id parameter of loadRoots and a load step
  def failure(f: SqlFailure): FailureKind                           // AssertionFailed, ForeignKey, Unique, Other
  def create(schema: SchemaDef): Vector[String]                     // DDL (9)
  def dropTable(table: String): String
```

`Database(source, …, dialect = Dialect.postgresql)` takes it; `Dialect.postgresql` is PostgreSQL's (`PostgresStatements`,
`PostgresQueryCompiler`, SQLSTATEs), and the session asks the dialect for every text it sends and for the meaning of
every failure (`DialectSuite`: a dialect that delegates and counts). Not behind it in 1.0, and stated so: the schema
module reads PostgreSQL's catalogue and refuses another dialect; `ormVerify` runs against PostgreSQL; the policy's
conditions render PostgreSQL's SQL; the drivers (`JdbcSource` on pgJDBC, `NodePgSource`) are PostgreSQL's, and their
`plan_cache_mode` stays a startup option of theirs. SQLite's module brings its own `ConnectionSource`.

The SPI's members name the mapping model and are **not frozen with 1.0's API**: SQLite's save is a list of statements
with an expected count each, run in one transaction, where PostgreSQL's is one statement with its assertion inside
(5.4), so 1.1 widens `AggregateStatements`' writes from one text to such a list. Only the ORM's own dialect modules
implement the SPI; an application only chooses one.

**What stays free of dialects** (the public API): `Entity`, `Root`, `Ref`, the annotations, `Session` (load, save,
delete, `saveAll`, `refresh`, transactions, `retrying`), the query DSL and its operations, the exceptions, tenants and
locales, `OrmJson`. Dialect-bound by nature: `sql"…"` and `Session.rows` (their text is the database's), and
`DatabaseError.sqlState`, whose values differ.

**Options.**

| | Option | Cost | Consequence |
|---|---|---|---|
| (a) | SQLite in 1.0 | About 3 to 4 weeks before the ORM's 1.0: the SPI, SQLite's statements, schema, query leaves, policy, the drivers and gates | The ORM's 1.0 waits; the other repositories are not affected (the ORM follows the joint release anyway, 14.2 point 4) |
| (b) | **The seams in 1.0, SQLite in 1.1** | About 2 days now: the dialect SPI as an internal interface, PostgreSQL behind it, `Database(source, dialect)` additive, nothing in the public API naming PostgreSQL. SQLite as the module `scala-ee-orm-sqlite` in 1.1 (about 3 weeks) | 1.0 ships as planned; 1.1 adds SQLite without breaking 1.0's API |
| (c) | SQLite later, nothing now | Nothing now | A later SPI may need a change of 1.0's API (`Database`, `DatabaseError`) |

**Recommendation: (b).** In order: the JVM (`sqlite-jdbc`), Node.js (`node:sqlite`), the native image, then the
browser (`sqlite-wasm`), which needs the owner's word on the npm package.

**Effort for SQLite, by part** (an estimate): the SPI and PostgreSQL behind it 2 days; SQLite's load and save
statements, with the client-side assertion, 4 days; codecs' column types, `@Localized`, arrays 2 days; the query
compiler's leaves 2 days; schema, `ormValidate`, `ormVerify` 2 days; the policy's conditions 1 to 2 days; drivers on the
JVM and Node.js 2 days, the native image 1 to 2 days; the gates 3 to 4 days. The browser on top: 3 to 5 days.

**Gates with a SQLite row.** G1 (the save's semantics, E-O2's cases: a forged child id undone, stale, `AggregateDamaged`,
`StillReferenced`); G2 (the same conformance program and golden file on the JVM, in the native image and on Node.js); G4
(the query shapes and loading on access, with the operators SQLite refuses listed). G3 gets a SQLite row against
hand-written JDBC only; Hibernate has no supported SQLite dialect.

**Downloads.** `sqlite-jdbc` into the Coursier cache (allowed as Hibernate was). `node:sqlite` is built in. The browser's
`@sqlite.org/sqlite-wasm` is an npm package: the owner's word first.

### 14.5 The ORM in the browser (Q-O17)

**[D]** The owner, 2026-12-08: "wir wollen mit dem ORM auch den Browser unterstüzen". The browser is the last target of
SQLite's track (14.4: the JVM, Node.js, the native image, then the browser). The plan's points as the owner confirmed
them the same day ("jupp", all as recommended), point 6 open:

| # | Point | Decision |
|---|---|---|
| 1 | Thread model | The ORM runs in a Web Worker on `@sqlite.org/sqlite-wasm`'s synchronous API: the direct-style `Session` needs no suspension, so no JSPI, and every current browser runs it. The page talks to the worker by messages |
| 2 | Persistence | OPFS through the VFS `opfs-sahpool`: no `COOP`/`COEP` headers from the server; one connection per origin and database |
| 3 | Several tabs | One tab holds the database (Web Locks); another tab waits or shows "open in another tab" |
| 4 | Browsers | The current Chrome, Edge, Firefox and Safari |
| 5 | Output | Scala.js's JavaScript first; WebAssembly later |
| 6 | Schema changes | The owner wants a tool like the application's `hibernate-ddl-manager` ("Wir hatten extra hibernate-ddl, sowas brauchen wir auch hier wieder"): the ORM DDL manager of 14.6, in 1.1, which the browser module uses to create and change its schema |
| 7 | Synchronisation | None: the browser's data stay local; no exchange with a server |

The npm package `@sqlite.org/sqlite-wasm` may be installed into this project's `node_modules` only (as `pg`, 14.2
decision 8). Browser work starts when SQLite on the JVM and on Node.js is committed.

**[V]** Draft 0.25, the browser module as built (`docs/browser/report.md`, E-O41): `scala-ee-orm-sqlite-browser`
(Scala.js) over `@sqlite.org/sqlite-wasm` 3.54.1. `BrowserSqlite.open(file)` takes the Web Lock
`scala-ee-orm:<directory>` (the VFS `opfs-sahpool` holds every file of its directory, so the directory is the unit),
installs the VFS and opens the file; a second tab gets `OpenInAnotherTab` at once, or waits with `waitForLock`, and a
failed opening lets the lock go. After the asynchronous opening everything is synchronous: `BrowserSqliteSource` is
one connection set up as the other SQLite sources. G2 in a module worker on OPFS, then the DDL manager adopting the
schema: PASS in Chromium 153 and Firefox 161, the second tab refused; WebKit (Playwright's Windows build, 26.6) has no
synchronous access handles in OPFS and passes with a database in memory; Safari on macOS is not checked here (no Mac).
On Node.js the same module runs in memory as a row of `conformanceCheck` (`node-wasm-sqlite`). Plain JavaScript, an
ES module; WebAssembly output later (point 5). Reflection 1.0.0's plugin cannot read a call of `js.Promise#then`
(F-B1); it is fixed in Reflection 1.0.1 (510ca35), to which this build moved with the family on 2026-12-08, so the
sample calls `then`.

### 14.6 The ORM DDL manager (1.1)

**[D]** In 1.1, with SQLite and the browser, for PostgreSQL and SQLite (the owner, 2026-12-08, on a decision card: "In
1.1 mit SQLite/Browser"; 14.2 point 17). ORM 1.0 keeps the schema module of 9 (`validate`, `apply-safe`, `plan`) for
PostgreSQL. The model is the application's `hibernate-ddl-manager` 1.2.1 (read, not changed; PostgreSQL only):

* **Taken over.** A history table: revisions without gaps, a fingerprint chain, the applied model as JSON and the
  statements run; the plan compares the mapping with the last applied model, and the live database is checked against
  it. Renames only by stable ids (`@SchemaId`, as 9 has them). A risk per change; drops and renames back need an
  approval. Type changes only as widenings (a longer text limit, `int4` to `int8`, more `numeric` digits); anything
  else is a manual migration that is then accepted by its target fingerprint. Declarative backfills (a literal, another
  column, `coalesce`, `concat`) when a column becomes required, with a checksum: a changed rule needs a new id. The
  adoption of an existing database as revision 1 (the applications that start on ORM 1.0). A read-only preview. One
  transaction for the DDL and the history entry.
* **New.** Platform-neutral, over the `ConnectionSource`, so that it runs on the JVM, Node.js and in the browser's
  worker. A SQLite backend: `ALTER TABLE` of SQLite adds and renames columns only, so a change of type, nullability or
  constraint rebuilds the table (create, copy, drop, rename, `foreign_key_check`) in one transaction under
  `BEGIN EXCLUSIVE`. Approvals in the application's code where no operator is (the browser), and, optionally, data
  declared a cache: an unapproved change then drops and recreates the database instead of failing the start. An sbt
  task for the preview beside `ormValidate`.
* **[D] The Scala hook per revision** (the owner, 2026-12-08: "oh ja"), for data changes a backfill cannot express:
  application code keyed by revision and its own id, run inside the migration's transaction after the revision's DDL,
  recorded with its id and checksum in the history like a backfill (a changed hook needs a new id); on PostgreSQL and
  SQLite, the JVM, Node.js and the browser's worker alike (it is synchronous code over the session's connection).
* **Effort.** About three weeks: model, planner and history 5 days; PostgreSQL's backend 3; SQLite's with rebuilds 4;
  Node.js, the browser and the hook's room 2; tests 3. After SQLite on the JVM and Node.js, before or with the browser
  module.

**[V]** Draft 0.24, the core as built (`docs/ddl/report.md`, E-O40): the module `scala-ee-orm-ddl` (JVM and Scala.js;
`DdlManager`, `Planner`, `Model`, `DdlBackend`, PostgreSQL's backend) and SQLite's backend in `scala-ee-orm-sqlite`
(`Sqlite.ddl`). Built: the history `orm_schema_history` (revision, previous and own fingerprint, the model as JSON,
the statements, the time), its check (no gap, each fingerprint SHA-256 of its model, the chain); the plan from the last
model by stable id; risks and approvals (`drop:t`, `drop:t.c`); `integer` to `bigint` as the one widening, other types
refused; a required column for a table with rows blocks (no backfill yet); adoption; a manual migration accepted by
fingerprint; data declared a cache discarded instead of a blocked migration; a preview without lock; one transaction
with the lock (PostgreSQL's advisory lock, SQLite's `BEGIN IMMEDIATE`), the DDL and the history's row; SQLite's
rebuilds with foreign keys off and `foreign_key_check` before the commit. Not yet: backfills, a check of the live
database against the model (PostgreSQL's `Catalog` and a reader of SQLite's pragmas), the sbt preview task, and the
hook per revision (decided, draft 0.25).

**[V]** Draft 0.63, the move from Hibernate (1.1, WP18, A-O6; `docs/wp18/report.md`): `DdlManager.adoptLive()` records
the catalogue as revision 1 (the schema Hibernate left); the planner matches an adopted table or column, which has no
stable id, with the target's of its name; `timestamp(6)` is `timestamp`; a primary key that only reorders its columns
is dropped and added. A hook declares what it `fills` (a new required column needs no backfill), `converts` (a type
change the planner refuses, the old column renamed `<c>#old` until dropped) and its `approvals`; on PostgreSQL a
revision with hooks runs its additions, then the hooks, then its drops and the `not null` of what they filled. The
recipes are `HibernateMove.ownedToOne`, `linkTenant` and `largeObjects` (`lo_get` into `bytea`, every row checked by
length and SHA-256, `lo_unlink` with `unlink:t.c`), beside `I18nMigration.fromHibernateI18n`. Rehearsed on the
laboratory's copy of `stack_hibernate` (`pilot/user` `Wp18Suite`), never on real data.

**[V]** Draft 0.26, the remaining items as built (`docs/ddl/report.md`, E-O42):

* **Backfills** (`MigrationOptions.backfills`): a declarative value (`Fill`: text, integer, boolean, another column,
  `coalesce`, `concat`) for a new required column of a table with rows, or for the nulls of a column set `not null`;
  without one either blocks. PostgreSQL adds the column nullable, fills it and sets it `not null`; SQLite selects the
  value in its rebuild. Used once: id and checksum in the history; a recorded id with another checksum blocks.
* **Hooks** (`MigrationOptions.hooks`): `Hook(id, checksum, run)`, run after the revision's DDL in the migration's
  transaction, with the models before and after and the connection (`HookContext.execute`, the dialect's
  placeholders). Once per database: recorded by id and checksum, a changed one blocks; a hook alone makes a revision; in
  a created, adopted or discarded schema it is recorded as skipped. A failure rolls the migration back.
* **The live check** (`Drift`, `MigrationOptions.checkLive`, `DdlManager.drift()`): the database against the last
  applied model before every migration, against the target for an adoption or a manual migration; a difference blocks.
  Compared: tables, columns (type, nullability), primary, unique and foreign keys by columns and target, indexes by
  columns. PostgreSQL reads its `Catalog` (the schema module, now also for Scala.js), SQLite its pragmas.
* **The sbt preview** `ormMigrationPreview` beside `ormVerify`, on `ormVerifyUrl`, PostgreSQL or SQLite: status,
  changes, statements, blockers, without a change. Since 1.1 (WP4) `ormMigrationSettings` names an object of the
  application extending `MigrationSettings` (`@reflect`, inherited), whose options the preview plans with; without it,
  it knows no approvals, backfills or hooks of the application.

### 14.7 The 1.1 plan: the owner's decisions (E-O43)

On 8 December 2026 the owner started 1.1 ("Dann mal v1.1") and asked for i18n like `hibernate-i18n`, in the ORM
itself and not as a plug-in. The plan put twelve points to him. He took them as recommended ("Ja so ist gut"), except
D-I3, which he changed ("Mach mal die Fallback kette auf en", then "Direkt auf en"):

| # | Point | Decision |
|---|---|---|
| D1 | How 1.0 is released while 1.1 is built | The family's rule: a branch `1.0.x` from eb9b2fa (draft 0.20, the last 1.0 code), with only the 1.0 part of the move to Reflection 1.0.1. The owner releases 1.0.0 from it. `master` is `1.1.0-SNAPSHOT`, and `apiCheck` (MiMa and TASTy-MiMa) checks its modules against 1.0. A fix for 1.0 is made on `1.0.x` and taken into `master` |
| D2 | Maps of owned entities (P1-F5) | Not in 1.1; in 1.2 only if the application needs one |
| D3 | Typed PostgreSQL forms (P2-F4) | In 1.1: `distinct on` and `row_number`, `rank`, `dense_rank`, `lag`, `lead`, typed, on SQLite where it has them; CTEs stay with `sql"…"` |
| D4 | `sql"…"` and tenants (P5-F3) | `Session.rows(sql"…".from[T](…))` declares its sources and gets the tenant condition; without a declaration, a tenant-scoped session refuses a fragment that names a tenant table |
| D5 | Browser output in WebAssembly (14.5 point 5) | Not in 1.1 |
| D6 | Safari and G3 over a network hop | The owner opens the browser page once on a Mac or an iPhone; G3 over a hop only with a second machine at hand, otherwise stated as open |
| D7 | `@Owner` as a query path (14.3) | Not in 1.1 |
| D-I1 | i18n storage | The JSON column of 8.2 stays: one statement per load and save, the same on SQLite and in the browser |
| D-I2 | Concurrent edits of different locales | The aggregate's one version stays; a save writes only its locale's key |
| D-I3 | The fallback chain | **A read takes the session's exact locale, then `en`, then the language the value has** (`de-AT` → `en`, no step through `de`). Among several remaining languages: the class's (`@Localized(fallback = …)`), then the database's locales in order, then key order. A value in one language is never read as null. The database's locales still name the locales a session may use and, by their head, the write locale of a session without one. `1.0.x` keeps the chain of 8.2 |
| D-I4 | Translated types | Any member type with a text codec (value classes, enums, `Markdown`-like types) |
| D-I5 | Data from `hibernate-i18n`'s translation tables | A recipe, a DDL manager hook (14.6), documented and tested; no run-time mode |

The work packages, in order: WP0 the branches, WP1 queries (D3, D4), WP2 i18n (D-I1 to D-I5, P5-F4), WP3 mapping
limits, WP4 tooling, WP5 the open G2 and G3 points, WP6 `@Owner` (14.3, XR-O5), WP7 the mapper's XR-O4 and XR-O6, WP8
Validation's `PropertyPath` (Q-V21), WP9 the release.

**[V]** WP0 as built: `1.0.x` from eb9b2fa with the 1.0 part of the move to Reflection 1.0.1 (76 tests, `ormValidate`, `conformanceCheck` PASS, `publishLocal` of 1.0.0-SNAPSHOT); `master` at `1.1.0-SNAPSHOT` with `apiCheck` (MiMa and TASTy-MiMa against that `publishLocal`, the JVM rows of the ten modules of 1.0). Its first run found one break, `core.Compiled`, which 1.1 had given a third field: it keeps 1.0's shape again, the counting statements of SQLite are a subclass, `CountingCompiled`. TASTy-MiMa also reported the generated `toString` of `Compiled` missing in each of the four variants tried with an explicit companion (not in the one without), so it has none.

**[V]** The stack's packages (2026-12-08, the stack plan's A-O1 to A-O13, the owner's yes to Q-AS9): WP10 transactions and the unit of work (`docs/uow/design.md`), WP11 many-to-many, WP12 codecs and ignored members, WP13 unique keys and composite indexes, WP14 lifecycle callbacks, WP15 locks and the query language's gaps, WP16 lazy loads after another writer, WP17 a pool over any `DataSource`, WP18 the stack's data, WP19 what this document names and the code lacks, WP20 documents; decisions D-S1 to D-S6 and Q-UOW1 to Q-UOW4 **[D]** as recommended, by the owner's delegation of 2026-12-08, 14:44 (`ORM-1.1-PLAN.md`: D-S1 `@References` for an owned entity's id, D-S2 `LocalDateTime` as `timestamp`, D-S3 callbacks as traits, D-S4 no `StaleAggregate` on a read-only session's lazy load, D-S5 A-O8 without `union`, D-S6 no second-level cache in 1.1). They were fixed after a second pilot (A-O7): the user feature, `pilot/user`, `pilotUser/testFull` (6 tests on the laboratory), its findings F-UP1 to F-UP17 in `pilot/README.md`. One of them was a fault of WP1's D4, fixed with it: `sql"…".from[T]` shadowed the root's table only, so a table the aggregate owns was read across tenants and an undeclared fragment naming it was not refused; now every table of a declared aggregate is shadowed and checked (`Database.aggregateTables`).

**[V]** WP1 as built (draft 0.30, `docs/wp1/report.md`): window functions (`rowNumber`, `rank`, `denseRank`, `lag`, `lead` with `partitionBy` and `orderBy`), `Query.distinctOn` (PostgreSQL's `distinct on`, SQLite's first row by `row_number()`), `sql"…".from[T]` with the tenant's rows for every table of each declared aggregate and the refusal of an undeclared one, and late rows for `Query2`. `Wp1PostgresSuite` and `Wp1SqliteSuite` run the same cases on both databases; G2 has the line `query: window …` on every runtime. Two faults of the SQLite side came out and are fixed: `Query2`'s row was PostgreSQL's `json_build_array` (`QueryCompiler.pairRow`), and a `with` of a table's own name is a circular reference on SQLite (`Dialect.tableBehindCte`, `main."t"`).

**[V]** WP10's core as built (draft 0.31, `docs/wp10/report.md`): `TransactionOptions` with `session.transactionWith(options)` (a name of its own: an overload of `transaction(body)` caught bodies of type `Nothing`), joining rules, `RequiresNew` in a new session, read-only refusals before any statement, hooks around the commit, `TransactionTimedOut`; SQLite's one-writer refusals of `RequiresNew` (design 7).

**[V]** WP6's first part as built (draft 0.32, `docs/wp6/report.md`): `@Owner` (no column; ORM007 for a root, a `Ref`, the wrong class), the pointer kept by Property 1.1's containment hook at the mutation, also in a batch, set on load, checked and set by a save; a new aggregate gets its pointers at its first save or `session.track`. Moves between owners follow.
**[V]** `scala-ee-orm-rs` as built (draft 0.35, `docs/orm-rs/report.md`): `OrmUnitOfWork`, a request filter and a `RequestCompletion` on JAX-RS 1.1's stages (A-RS2): the unit opens after matching in the method's mode (`@Transactional`, `@ReadOnly` of the CDI module, `@ConsistentRead`, else the HTTP method), a write commits in `beforeWrite` before the status goes out, a failing commit becomes the error response, `afterCompletion` ends the unit; `OrmSessionBinder` for a `Session` parameter. F-ORS-1 to JAX-RS: a request's properties are not the servlet request's attributes, so the REST and the servlet unit cannot see each other. Fixed there (draft 0.39): the provider joins the servlet filter's unit, only the opener commits and ends it, a stronger mode is refused (`OrmRest.refusal`).
**[V]** CDI 6.1 as built (draft 0.36, `docs/wp10/report.md`): `CurrentSession.get` answers the session of the request's unit of work, whichever integration opened it, found through `Database.onUnitOfWork`, which the CDI extension registers; without a unit the request's own session in the scope of the application's `SessionScopes` bean; a second unit in one request is refused. WP10 is complete.
**[V]** WP7 as built (draft 0.37, `docs/wp7/report.md`): on the JSON mapper's 1.1, `OrmJson.configure` registers `OrmJson.RefAdapter` (XR-O4) and marks `@Owner` as an owner pointer (XR-O6); `SessionResolver` resolves references in its rounds; a registered `OrmJson.ref` keeps 1.0's string form and now reads `{"id": …}` too (D-W1 as built: the form follows the codec). F-W7-1 to the mapper: without the codec a string id is not read (fixed there in 0.39).
**[V]** WP8 as built (draft 0.38, `docs/wp8/report.md`): on Validation 1.1, a save's violations carry Validation's canonical `PropertyPath`; `UniqueKeys` turns a unique key the database refuses into a `Violation` with the same path, `propertyPath` and root as Validation's for that member, so `Violations.at` finds both. Keys are named by the application; since WP13 `@Unique` declares them and derives their names (`<table>_<columns>_key`), and the application pairs each name with its path.
**[V]** WP17 as built (draft 0.39, `docs/wp17/report.md`, A-O10): `JdbcSource.over(dataSource)` (a plain data source, pooled by the source) and `JdbcSource.pool(dataSource)` (a pool such as Agroal or HikariCP: borrow per lease, give back on release, a broken connection aborted; the plan setting once per physical connection). Parameters are bound as `Types.OTHER` on every kind, so a data source needs no pgJDBC property of the ORM's. Agroal drops a connection the server ended only with `PostgreSQLExceptionSorter` (or validation on borrow). On master every sibling is at 1.1.0-SNAPSHOT (JSON and Servlet moved in 0.39); F-W7-1 is fixed in the mapper, so D-W1's "a switched server still accepts the string" holds.
**[V]** WP21 as built (draft 0.40, `docs/wp21/report.md`, F-OV1): a client's document is checked against the loaded root's version before the mapper plans anything (`OrmJson.checkVersion`, `OrmJson.prepare`; `VersionCheck.IfPresent` by default, `Required`, `Off`), since the mapper only notes a read-only `version` and the save compares with the loaded, current version; a stale one is `StaleAggregate`, a missing required one `VersionRequired`; orm-rs maps them to 409 and 428 (`StaleAggregateMapper`, `VersionRequiredMapper`).

**[V]** A-O14 as built (draft 0.41, `docs/ao14/report.md`): module `rs-json` (`scala-ee-orm-rs-json`) behind JAX-RS's JSON module: `OrmEntityLoader` loads a root by id through the request's session (CDI's `CurrentSession`), `OrmVersionCheck` is WP21's rule as a `ChangeCheck` before the mapper plans (per application and per root), `StaleProblemsMapper` answers the mapper's problem `stale` with 409; `Session.loadedValue` and `Session.pendingChanges` read the state before a document without a statement. A reference's `loadedValue` is the snapshot's `Ref`; its id is `.flatMap(_.id)` (F-C4-4). `OrmJson.configure` registers the mapper's version hook (`Builder.version`), so a direct `mapper.prepare` refuses a stale document too; `configure(builder, versions = false)` is 1.0's mapper. A rule that decides whether a change is allowed belongs in a `ChangeCheck`, which sees the loaded target before the document.

**[V]** WP2 steps 1 to 4 as built (draft 0.42, `docs/wp2/report.md`): a localized member reads the session's exact locale, then `en`, then its `@Localized(fallback)` (or its class's), then the database's locales, then the first language it has in key order (D-I3; 8.2's chain on 1.0.x); any member stored as text may be localized (D-I4; ORM008 otherwise); `session.translations(entity)` is the exact-locale editor (`get`, `set`, `remove`, `texts`, `locales`, `copyInactive`), its edits written by the aggregate's next save in the same statement under its version. Exact-locale terms `in(locale)`, `exact`, `defined(locale)`, `missing(locale)` (`Expr.InLocale`). `UnitOfWork.current(db)` answers the unit this thread opened (A-O14 without CDI, `OrmEntityLoader.onThread`). `OrmJson.configureClient` is a client's mapper (no version hook), `configure` the server's.

**[V]** WP2 steps 5 to 7 as built (draft 0.43, `docs/wp2/report.md`): `@Localized(indexed = true)` gives an expression index per database locale on `(column ->> 'locale')`, the text of `in("locale")`, kept in `IndexDef` as a key text (binary interface unchanged), created and read back by the DDL manager on both databases. `LocaleResolver` (core) is where a request's locale comes from: `SessionScopes.of`, `OrmRest.acceptLanguage(db)` for JAX-RS, an application's `LocaleResolver` bean under CDI. The move from `hibernate-i18n` (D-I5) is a recipe: `I18nMigration.fromHibernateI18n` (module `ddl`) is a hook folding `<table>_translation` into the localized columns in the revision that adds them, with `emptyObjects` backfills for required members, refusing where one stays without a value. `conformance` has a localized member on every runtime (G2). JAX-RS 1.1 answers the mapper's `stale` with 409 itself; `StaleProblemsMapper` is optional.

**[V]** WP11 as built (draft 0.44, `docs/wp11/report.md`): a `SetProperty[Ref[T]]` on a root or an owned entity is a link table of the owning aggregate (3.2), `(tenant, owner, target)` keyed by the pair, the owner's key cascading, the target's restricting, both through the tenant (8.1); names by default or by `@JoinTable`. Its rows are written in the save's statement, the difference by sorted id sets; a change of links alone moves the root's version; the record is a `PropertyChange` of id arrays. Loaded on access with the member's `@BatchSize`, checked against the root's version (`StaleAggregate`). Query terms `includes`, `includesId`, `hasAny`, `hasNone` and paths through `each`. `ListProperty[Ref[T]]` was refused until WP11b (F-W11-2).

**[V]** WP12 as built (draft 0.45, `docs/wp12/report.md`): codecs for `LocalDateTime` (`timestamp`), `LocalTime` (`time`), `java.math.BigDecimal`, `Array[Byte]` (`bytea`), `Json` and `@JsonColumn` strings (`jsonb`), on both databases. The open SPI is `ColumnConverter[T, C]`, named on a member with `@Convert(object)`; queries compare stored forms. `@Transient` members and parameterless `def`s are left alone. The annotation of 3.6 is `@JsonColumn`, not `@Json`, so that it never shadows the JSON type. Large objects (`Deferred`) are not built: the stack does not need them.

**[V]** WP11b as built (draft 0.46, `docs/wp11b/report.md`): a `ListProperty[Ref[T]]` on a root or an owned entity is a link table with a position column, `(tenant, owner, position, target)` keyed by `(owner, position)` (duplicates allowed), the position column named by `@OrderColumn` (default `position`). The difference is by position: a changed target updates its slot, a longer list inserts, a shorter one deletes its tail; on PostgreSQL in the save's one statement, on SQLite as steps. The record is a `PropertyChange` of the ids in order. Loading and query terms are WP11's. A SQLite save skips each checked step whose parameter array is empty.

**[V]** WP12b as built (draft 0.47, `docs/wp12b/report.md`): `Property[Deferred[T]]` and `Property[Option[Deferred[T]]]` keep `T`'s column, which no load and no query selects (the row answers the entity's id in its place); `get` reads it through the session that loaded the row, one statement, then keeps it; `Deferred.of(v)` is a change, a stored value never is (compared by identity); a change record shows a value not read as null. An update sends every column but the deferred ones it does not write (a form with changed columns only was slower, E-O44). For F-C4-1: the stack's `Core#Media.data` and `preview_data`.












---

### 14.8 What 1.1 contains (release candidate, WP9)

**[V]** Draft 0.64, 9 December 2026: every work package of the 1.1 plan is built (`ORM-1.1-PLAN.md`, WP0 to WP21;
the reports under `docs/`), WP18 on the laboratory only. In short (`CHANGELOG.md` has the list): SQLite on the JVM,
Node.js and in the browser (14.4, 14.5); the DDL manager with the move from Hibernate (14.6); queries, i18n, link
tables, codecs, deferred values, keys and columns, callbacks, locks (WP1, WP2, WP11 to WP15, WP19); `@Owner` and JSON
references (WP6, WP7, 14.3); transactions and the unit of work with the servlet, CDI and JAX-RS (WP10, A-O14, WP21);
validation paths (WP8, F-C4-8); G2 through the web stack (WP5); the query language's coverage of the stack's SQL (WP22, draft 0.71) and its parts from selectors (WP23, draft 0.72). The modules of 1.0 are binary compatible with 1.0
(`apiCheck`). The release is the owner's: `docs/release-1.1.md` lists the gates as passed, what must come first (ORM
1.0.0, the siblings at 1.1.0) and the steps.

## 15. Roadmap and gates

**AP0, the Order slice.** Use Order, Customer, OrderLine, Product and Manufacturer on PostgreSQL 19.
Include a repeated product, an empty optional reference and two tenants. Use identical fixtures on the JVM,
in a native image and on Node.js. These are proposed acceptance tests for the ORM prototype.

| Gate | Evidence |
|---|---|
| G1 PostgreSQL 19 | E-O2 to E-O6 repeated with the same results; a save with a forged child id is undone by the assertion and reported as `AggregateDamaged`. **Met** 2026-12-08 (E-O16, E-O18) |
| G2 Three runtimes | Run load, edit, save, no-op save, stale conflict, locking read and rollback through pgJDBC on JVM and native image and through the direct `Session` on Node.js linked to WebAssembly with JSPI, suspending through the servlet, CDI and the resolver with two interleaved requests. Compare 10.3, including collection order and holder identity. Assert one leased client per transaction and release on success and failure. **Met for the runtimes** 2026-12-08 (E-O28, `docs/phase4/report.md`): the conformance program equal to its golden file on all three, two interleaved programs suspending in the driver on WebAssembly; suspension through the servlet, CDI and the resolver is open (P4-F1), and the lease count per transaction is not asserted on its own. **Met in full** 2026-12-09 (WP5, `docs/wp5/report.md`): the web line of the `wasm` row and the `leases` line on every runtime |
| G3 Cost | Compare a page of 50 aggregates and a save with Hibernate 7.4 and hand-written JDBC on a quiet machine with a network hop. Record p50, p99, round trips, bytes and allocations. Measure `scala-ee-json` against binary decoding on JVM and check wire fidelity on every target. **Met on the JVM over loopback** 2026-12-08 (E-O23, E-O27, `docs/g3/report.md`): page median within 1.06 to 1.18 of Hibernate's, lower tails, 3 statements per save against 8.5, three times the allocation, 1.9 times since G3-F3 (E-O32, `docs/perf-alloc/report.md`); the network hop, a quiet repeat and the other targets are open |
| G4 Queries and loading on access | Port E-O7 and the twenty most frequent application query shapes. Run the path-based DSL against PostgreSQL. Check the cases below and measure construction and rendering separately from execution |
| G5 Web integration | Exercise the lifecycle and resolver cases below with the actual adapters. Record unsupported mapper features separately. A stub cannot establish end-to-end support |

**G4 cases.** Assert zero entity constructions and getter calls while building queries and plans. Check
`o.status === 5`, using the entity as a value, an invalid join and a wrong projection type as compile failures.
Reject a missing `Ref` descriptor, an unmapped member and a scalar fetch endpoint before SQL. Compare the
selector and captured path for the same member. Exercise a self-join, a correlated subquery, optional
navigation and tenant predicates. Load on access through `lines`, `product.get` and `manufacturer` with `@BatchSize`: one
statement per step and chunk, one object per referenced identity, stable root pagination, no SQL on a second access,
`StaleAggregate` when the root changed between steps, `NotLoaded` after close, the rule of Q-O13.

**G5 cases.** Interleave requests from different tenants. Exercise delayed lookups, duplicate identities,
an already-held but refused id, a foreign child id, invalid input, a stale plan, a stale database version,
a failed future, timeout and disconnect. Check one answer per request in order, no mutation on preparation
failure, no I/O during application, correct rollback or unknown outcome and exactly-once cleanup. Test both
in-memory resolution and, once available, asynchronous rounds. Keep the latter open until the mapper supplies
the required entry point and reference SPI.

**State (2026-12-08, `docs/ap0/report.md`).** G1 met. G2's JVM part (pgJDBC on HotSpot) and G4's loading half met
with the stand-in for XR-O2 (E-O17). G2 on native image and Node.js, G3, G4's queries and G5 are open. Phase 1 on the
JVM is done (`docs/phase1/report.md`, E-O19, E-O20); phase 2 too (`docs/phase2/report.md`, E-O21, E-O22):
G4 is met for queries on the JVM except the application's own query shapes, which come with the pilot (P2-F8). XR-O2
is used since draft 0.10 (E-O24). Phase 3 is done on the JVM (`docs/phase3/report.md`, E-O25, E-O26). G3 is met on the JVM over
loopback (`docs/g3/report.md`). Phase 4 is done (`docs/phase4/report.md`, E-O28, E-O29): G2 met for the runtimes, the
integrations built and tested on the JVM. Phase 5 is done (`docs/phase5/report.md`, E-O30): tenants, localized text,
single-table inheritance, and the pilot (`pilot/gallery`, the application's gallery with its queries, tenants, locales and
field hierarchy), which also gives G4 the application's own query shapes of one context (P2-F8). The phases of 1.0 are done. Property Policy's PP4 is done on the ORM (`docs/pp4/report.md`, E-O31): the policy's conformance kit passes against PostgreSQL 19. G3-F3 reduced the page's allocation from 1.9 to 1.2 MiB and its median by about a tenth (`docs/perf-alloc/report.md`, E-O32); the rest (Property's nodes, the driver's text, a decoding without `Json`) waits, as the owner accepts the memory where it costs no performance.

### Implementation phases

| Phase | Content | Needs |
|---|---|---|
| 1 | Mapping model, load, save, delete, sessions, transactions, errors on JVM | G1–G4 for the shared design |
| 2 | Query language, projections, bulk statements, keyset paging | 1 |
| 3 | Schema module, `ormValidate`, `ormVerify`, the sbt plugin | 1 |
| 4 | Node.js (WebAssembly with JSPI) and native-image conformance, optional CDI, validation, servlet and mapper integrations | 1 and G2. Require G5 for the corresponding web features |
| 5 | Tenant, locale and translations; inheritance; pilot: one bounded context of the existing application moved over | 2, 3 |
| 1.1 | `@Owner` (Q-O15, 14.3); the mapper's reference SPI (XR-O4); SQLite (`scala-ee-orm-sqlite`, Q-O16, 14.4), the browser (Q-O17, 14.5), the ORM DDL manager (14.6) | Property 1.1 with XR-O5; the mapper's 1.1 with XR-O4 and XR-O6; `sqlite-jdbc` in the Coursier cache |
| Later | Standby reads with `WAIT FOR LSN`; an explicit cache; outbox; `Deferred` values; a pipelined executor; other read shapes | Measurements |

---

## 16. Evidence

Database experiments E-O2 to E-O7 used PostgreSQL 18.6 on Windows 11 over loopback. The laboratory schema
held 2,000 customers, 500 products, 100,000 orders, 800,000 order lines and 200,000 shipments. The
[experiment notes](evidence/README.md) and raw outputs remain unchanged. E-O11 to E-O13 record a sibling
source and report review on 6 December 2026. No new ORM measurement is claimed.

| Id | Kind | What | Files |
|---|---|---|---|
| E-O1 | src | PostgreSQL 19 release notes (released 2026-11-19) and the pages for `INSERT`, `WAIT` and comparison functions, read 2026-12-03: what 19 has and has not | `E-O1-postgresql-19.md` |
| E-O2 | exp | Semantics of the one-statement save, T1 to T8b: insert of a new aggregate, missing parent, update with reordering, stale version, forged child id, deferrable uniqueness, mutual foreign keys, a row changed twice, the lock-and-count gate, JSON fidelity out and in | `E-O2-write-semantics.txt`, `lab/02-write-semantics.sql` |
| E-O3 | exp | Two connections, the second writer starting while the first is uncommitted, at READ COMMITTED and REPEATABLE READ, with server timestamps; and a locking graph read against a concurrent writer, as one statement and as lock-then-read | `E-O3-concurrency.txt`, `E-O3b-lock-read.txt`, `lab/03-concurrency.sh`, `lab/04-lock-read.sh` |
| E-O4 | exp | Read shapes for a page of 50 orders with customer, lines, products and shipments: nested, normalised branches, one JSON array per table, three statements; three series | `E-O4-read-shapes.txt`, `E-O4b-read-shapes.txt`, `E-O4c-read-rounds.txt`, `lab/bench/read-*.sql` |
| E-O5 | exp | The aggregate save through pgJDBC 42.7.13 on JDK 25: one statement, classic transaction, five statements in one round trip; one and eight connections; plan cache modes; arrays against JSON; atomicity on error | `E-O5-write-bench.txt`, `E-O5b-write-detail.txt`, `lab/bench/WriteBench.java`, `lab/bench/WriteBench2.java` |
| E-O6 | exp | Masked updates: reuse of an untouched TOAST value and WAL volume, NULL under the mask, heap-only updates; the plan of the save statement at its seventh execution | `E-O6-masked-update.txt`, `E-O6b-hot-and-plan.txt`, `lab/05-masked-update.sql`, `lab/06-hot-and-plan.sql` |
| E-O7 | exp | The alias-instance DSL: compiled with Scala 3.9.0 and sbt 2.1.2 against a copy of the scalar part of the Property core (working tree of 2026-12-03; three unfinished collection files left out); statements run on PostgreSQL; `Ref` against Property's equality rule | `E-O7-dsl-prototype.txt`, `lab/dsl/` |
| E-O8 | code | Text survey of the existing application's Hibernate use: counts of mappings, queries, graphs, locks, tenant and locale handling; the stack's rows and the 1.1 package answering each in the addendum (A-O13, WP20) | `E-O8-existing-application.md`, `docs/wp20/e-o8-addendum.md` |
| E-O9 | src | Scala.js 1.19 and 1.22 release notes and the WebAssembly backend page (stable since 1.22; JSPI; orphan `js.await`; limits); node-postgres pipelining page (opt-in; a `Sync` after each query), read 2026-12-03 | `E-O9-platform-sources.md` |
| E-O10 | doc | Original sibling architecture documents as of 2026-12-03, including Property 0.6, Reflection 0.9 revision 10, CDI 0.14 and Validation 0.1 | Historical basis of 2.3 |
| E-O11 | code, report | Property 23, Q-P60, Q-P62, A-P11. Structural resolution, capture scopes, collection markers and `Ref` pilot. The pilot uses an in-memory fetch store | [Phase 6 report](../../scala-ee-property/docs/phase6/report.md), [PathCapture](../../scala-ee-property/path/src/main/scala/com/anjunar/scalaee/property/path/PathCapture.scala), [ResolvedPath](../../scala-ee-property/resolution/src/main/scala/com/anjunar/scalaee/property/resolution/ResolvedPath.scala), [RefPilot](../../scala-ee-property/pilots/src/main/scala/com/anjunar/scalaee/property/pilots/orm/RefPilot.scala) |
| E-O12 | code, report | JSON Mapper J4, synchronous resolution, planned writes and validation. Sections 9.4 and 16.4 describe the integration still needed. Validation 9.6 defines the pre-write hook | [Mapper architecture](../../scala-ee-json-mapper/docs/ARCHITECTURE.md), [Resolver](../../scala-ee-json-mapper/mapper/src/main/scala/com/anjunar/scalaee/json/mapper/spi/Resolver.scala), [Changes](../../scala-ee-json-mapper/mapper/src/main/scala/com/anjunar/scalaee/json/mapper/Changes.scala), [J4 report](../../scala-ee-json-mapper/docs/j4/report.md), [Validation](../../scala-ee-validation/docs/ARCHITECTURE.md) |
| E-O14 | decision | The owner's answer of 2026-12-08 to section 14, "alle wie empfohlen, JSPI", passed on by the project's coordinator; his answer to Q-O7 of the same day, which Q-O12 follows up | This document, section 14 |
| E-O16 | exp | PostgreSQL 19.0: `error_on_null` (SQLSTATE 22004), the save statement with the assertion (correct version, forged child id, stale version), `saveAll` all or nothing | `ap0/evidence/E-O16-assertion-pg19.txt`, `ap0/evidence/lab/07-assertion.sql` |
| E-O17 | code, test | AP0's Order slice on the JVM: `api`, `core`, `jdbc`, `poc-tests` (13 tests against 19.0: mapping, insert, load on access, `@BatchSize`, `Ref.get`, the diff save, unloaded collections, stale writer, stale between steps, the assertion, `LoadInBatch`, `NotLoaded`, delete, transaction); the statement texts | `ap0/report.md`, `ap0/evidence/statements.sql` |
| E-O18 | exp | E-O2, E-O3, E-O6 repeated on 19.0 with the same results; E-O4 and E-O5 repeated as a pinned load run, same ordering | `ap0/evidence/*-pg19.txt` |
| E-O19 | exp | `plan_cache_mode` `auto` against `force_generic_plan` on the phase-1 aggregate: 300 rounds of fresh connections (A/B) and a steady state, pinned under LOADRUN.lock | `phase1/evidence/E-O19-plan-cache-pg19.txt`, `poc-tests/…/PlanCacheBench.scala` |
| E-O20 | code, test | Phase 1 on the JVM: aggregates of any fixed depth, owned sets and to-one entities, value arrays, `jsonb`, `@Embedded`, `saveAll`, `refresh`, `retrying`, read-only sessions, validation hook, `Uuid7` from a cryptographic source; 30 tests against 19.0; the statement texts | `phase1/report.md`, `phase1/evidence/statements.sql` |
| E-O21 | exp | Building and compiling a query against executing it, four shapes (E-O7's (a) and (b) among them) on 2,000 orders, before and after late rows (P2-F1); pinned under LOADRUN.lock | `phase2/evidence/E-O21-query-cost-pg19.txt`, `poc-tests/…/QueryBench.scala` |
| E-O22 | code, test, decision | Phase 2 on the JVM: the query language (7.3), 11 tests against 19.0 (41 in all); the owner's twelve decisions of 2026-12-08, "alles wie empfohlen", passed on by the coordinator | `phase2/report.md`, section 14.2 |
| E-O23 | exp | G3 before G3-F1 and G3-F2 on a quiet machine: page and save against Hibernate 7.4 and JDBC, statement shapes of a load step; pinned under LOADRUN.lock | `g3/evidence/E-O23-g3-pg19.txt` |
| E-O24 | code, test | XR-O2 used: hydration unloads, any access loads through the session (Property 7.9), `Property.inPropagation` for Q-O13, the stand-in removed; writes before a load now load first; the refresh caveat tested; 48 tests against 19.0 | `core/…/Session.scala`, `poc-tests` |
| E-O25 | exp | The sbt plugin in the metabuild on `pocTests`: `ormValidate` and `ormVerify` pass for the slice, find a missing table, and report `BadModel.scala`'s classes | `phase3/evidence/E-O25-orm-plugin.txt` |
| E-O26 | code, test | Phase 3 on the JVM: the derived schema, catalogue, comparison and three modes; `ormValidate` and `ormVerify`; 6 tests against 19.0 (48 in all) | `docs/phase3/report.md` |
| E-O27 | exp | G3 after G3-F1 (flat load steps) and G3-F2 (no UUID draw in hydration), three runs, pinned under LOADRUN.lock on a machine that was not quiet | `g3/evidence/E-O27-g3-final-pg19.txt` |
| E-O28 | exp | G2: the conformance program on HotSpot, in a native image and on Node.js linked to WebAssembly with JSPI over node-postgres, against its golden file; two interleaved programs | `phase4/evidence/E-O28-g2-conformance.txt`, `conformance/` |
| E-O29 | code, test | Phase 4: changes of a save, save observers, the validation, CDI, JSON mapper and servlet modules; 11 tests against 19.0 (59 in all) | `phase4/report.md`, `phase4/evidence/E-O29-phase4-tests.txt` |
| E-O30 | code, test | Phase 5: tenants, localized text, single-table inheritance (6 tests, 65 in all) and the pilot (3 tests) against 19.0; the conformance program equal to its golden file on HotSpot and WebAssembly | `phase5/report.md`, `phase5/evidence/E-O30-phase5-tests.txt`, `../pilot/` |
| E-O35 | decision, code, test | The owner's answer to Q-O16 on a decision card, 2026-12-08: "Nahtstelle in 1.0, SQLite in 1.1"; the seam built: `spi.Dialect`, `Database(…, dialect)`, `DialectSuite` (a delegating dialect sees every statement, query, binding and failure), 73 tests in `pocTests`, the pilot's 3, `conformanceCheck` PASS on the JVM, WebAssembly and the native image | This document, 14.4; `core/…/spi/Dialect.scala`, `core/…/core/Dialects.scala` |
| E-O36 | decision | The owner on the browser, 2026-12-08: "wir wollen mit dem ORM auch den Browser unterstüzen"; points 1 to 5 and 7 confirmed ("jupp"); on point 6: "Wir hatten extra hibernate-ddl, sowas brauchen wir auch hier wieder" | This document, 14.5 |
| E-O37 | code, test | SQLite on the JVM (14.4, `docs/sqlite/report.md`): the modules `sqlite` and `sqlite-jdbc`, a save as checked steps, SQLite's query leaves; `SqliteSuite` 13 tests (G1's cases and G4's shapes); on PostgreSQL unchanged: 73 tests in `pocTests`, the pilot's 3, `conformanceCheck` PASS on the JVM, WebAssembly and the native image | `docs/sqlite/report.md` |
| E-O38 | decision | The owner on schema changes, 2026-12-08: the ORM DDL manager "In 1.1 mit SQLite/Browser", on a decision card; `hibernate-ddl-manager` 1.2.1 read for it | This document, 14.6 |
| E-O39 | code, test | SQLite on Node.js and G2's SQLite row: `NodeSqliteSource` over `node:sqlite` (Node.js 26.4, SQLite 3.53.2), linked to plain JavaScript (`conformanceJs`); `conformanceCheck` PASS for PostgreSQL (JVM, WebAssembly, native image) and SQLite (JVM, native image, Node.js), SQLite's runs equal to `conformance/golden-sqlite.txt` | `docs/sqlite/report.md`, `conformance/golden-sqlite.txt` |
| E-O40 | code, test | The ORM DDL manager's core (14.6): `DdlPostgresSuite` and `DdlSqliteSuite`, 4 tests each over `ddl_note` in four versions (create, no change, an unapproved drop refused and then approved, a rename by stable id, `int` to `long`, `set not null` (a rebuild on SQLite), an index; a required column with rows, a refused type, a cache discarded; a manual migration, a broken history, adoption); 97 tests in `pocTests` and the pilot's, `ormValidate` OK | `docs/ddl/report.md` |
| E-O41 | code, test | The browser module (14.5): G2 and the DDL manager in a module worker over sqlite-wasm and OPFS, PASS in Chromium 153 and Firefox 161 with a second tab refused by the Web Lock and a run after the first tab closed; WebKit 26.6 (Windows) in memory; `conformanceCheck` with the row `node-wasm-sqlite`, 8 runs PASS | `docs/browser/report.md` |
| E-O42 | code, test | The DDL manager's remaining items (14.6): one more test in `DdlPostgresSuite` and `DdlSqliteSuite` (a backfill for nulls set not null, one for a required column, a hook with its context, a recorded hook not run again, a changed checksum blocked, a hook alone as a revision, a failing hook rolled back, hooks skipped in a new schema, the live check with a stray column); the live check found a wrong manual migration in the existing test; `ormMigrationPreview` on PostgreSQL and SQLite; 99 tests in `pocTests` and the pilot's, `ormValidate` OK, `conformanceCheck` PASS, the browser page PASS in Chromium and Firefox with the live check in the adoption | `docs/ddl/report.md` |
| E-O43 | decision | The 1.1 plan (14.7): the owner's decisions of 2026-12-08, twelve points as recommended except D-I3, changed to "the exact locale, then `en`" | `ORM-1.1-PLAN.md` beside the repositories |
| E-O44 | exp | An update's JSON with changed columns only against all columns (WP12b): G3's save, three alternating pairs pinned under LOADRUN.lock; the statement texts are the same, the ORM/Hibernate p50 ratio 1.42 against 1.37, so the full form stays | `wp12b/evidence/E-O44-update-shape-ab.txt` |
| E-O45 | review, code, test | The family's security review of 2026-12-12, OR-1 and OR-2: 16 cursors no page gave, on PostgreSQL and SQLite (`Phase2Suite`); seven texts that are no locale's name (`Wp2Suite`). No way to change a statement's text was found: every value is a parameter, every name comes from the mapping | `poc-tests/src/test/`, `core/.../Queries.scala` (`Cursor`), `core/.../core/QueryCompiler.scala` (`localeLiteral`) |
| E-O46 | code, test, measurement | PostgreSQL 15 to 19 (1.2): the suites, the pilots, the conformance program on the JVM and Node.js and the Scala EE Blog on 15.20, 16.16, 17.12, 18.7 and 19.0; the native image on 15.20; the old and the new save statement on 19.0 | `pg15/report.md`, `poc-tests/…/PostgresVersionsSuite.scala` |
| E-O47 | code, test | `ormValidate` by default (1.2): the scripted test `orm/validate-first` (a wrong `@Unique` ends each test task, `run`, `runMain`, `bgRun`, `bgRunMain` and `package` before a test or the program runs, on the JVM and Scala.js; one JVM for two runs over the same classes), `Phase3Suite`, `pocTests`; the Scala EE Blog with 1.1.0 and with this version | `docs/orm-validate/report.md` |
| E-O48 | code, test | SQLite's driver in a second class loader of one JVM (1.2): the first connection failed with "No suitable driver" before the change; the conformance program in SQLite on the JVM and in the native image after it; the examples of Scala EE Docs, two suites on SQLite in one sbt JVM | `docs/sqlite/report.md`, `poc-tests/…/SqliteDriverSuite.scala` |
| E-O49 | code | No reflection at run time (1.2): the class files of the published libraries' JARs, every row, scanned after a self-test that has to find every forbidden form; a `Class.forName` put into the core fails the scan | `build.sbt` (`reflectionCheck`), `project/ReflectionScan.scala` |
| E-O50 | code, test | Live queries (1.2): what a commit tells and which queries run again, on PostgreSQL 19 and SQLite; two servers with a relay each, ended connections included; ten lines of the conformance program on every runtime; two Chrome windows at one server and at two | `docs/live/report.md`, `poc-tests/…/LiveQueriesSuite.scala`, `ChangeRelaySuite.scala`, `conformance/…/LiveConformance.scala` |
| E-O51 | decision, code, test | Spaces of a tenant (2.1): the owner's decisions of 2026-12-31 on the separation, its name, its type and the read mode; `SpacePostgresSuite` and `SpaceSqliteSuite` (PostgreSQL 19.0, SQLite), one more case in `ChangeRelaySuite`, three more lines of the conformance program | `docs/spaces/report.md`, `poc-tests/…/SpaceSuite.scala`, `conformance/…/Conformance.scala` |
| E-O34 | decision | The owner's answer to Q-O15 on a decision card, 2026-12-08: "@Owner-Feld im Kind, in 1.1" ("Das Kind bekommt ein Besitzer-Feld, das beim Hinzufügen/Entfernen sofort gesetzt wird; braucht einen Hook in Property 1.1"), passed on by the coordinator | This document, 3.1, 14, 14.1, 14.3 |
| E-O33 | measurement | G3-F3: the ORM page's allocation profile after the changes, by first ORM frame and by class (JFR) | `perf-alloc/report.md`, `perf-alloc/evidence/E-O33-alloc-profile-after.txt` |
| E-O32 | measurement | G3-F3: `g3Bench` before (`9f83a7c`) and after, alternating, four runs pinned under `LOADRUN.lock`: 1.93 to 1.18 MiB per page, page median 1.19–1.24 to 1.07–1.10 of Hibernate's | `perf-alloc/report.md`, `perf-alloc/evidence/E-O32-alloc-before-after.txt` |
| E-O31 | code, test | Property Policy PP4: the policy's conformance kit (30 worlds, 3780 conditions, 14877 decisions) and the ORM's own policy tests (3 tests, 68 in all) against 19.0; the conformance program equal to its golden file | `pp4/report.md`, `pp4/evidence/E-O31-pp4-tests.txt`, `../policy/` |
| E-O15 | decision | The owner's answers of 2026-12-08: Q-O7 ("Eine Collection sollte immer 0 sein, bis man drauf zugreift …"), Q-O12 "B", Q-O13 and Q-O14 "ja passt" (as recommended), passed on by the coordinator | This document, 4.2 and 14 |
| E-O13 | doc, report | Servlet Q-S1, contracts A–C, request setup, XR-S3 and XR-S7. S0 experiment 1 exercised the shared core on four targets. It included no ORM driver | [Decisions](../../scala-ee-servlet/docs/evidence/E-S3-owner-decisions.md), [Servlet 7.3 and 12.5–12.6](../../scala-ee-servlet/docs/ARCHITECTURE.md), [S0 results](../../scala-ee-servlet/docs/s0/evidence/exp1/summary.txt) |

---

## Appendix A: comparison with draft 0.1

| Topic | Draft 0.1 | This proposal |
|---|---|---|
| Unit of work | A transaction: every operation runs inside `db.transaction` | A statement: every operation is atomic alone; transactions for multi-aggregate work and locks |
| Connection | Pinned for the transaction, across application code | Leased per statement |
| Graph read | A plan of several statements; a consistent graph needs `REPEATABLE READ` from the start | One statement, one snapshot |
| Not yet loaded | A relation handle that loads through its live transaction and fails after it | Since draft 0.5: a collection or `Ref` that loads on first access through its open session, in chunks (4.2). Drafts 0.2 to 0.4: a `Ref` value; resolved by a fetch plan or by `Session.fetch` |
| Graph write | `merge` with three inputs: new graph, transaction-local graph, sparse command; topological ordering, grouping by statement shape and mask | `save`: one diff, one statement per root type, masked |
| Dirty tracking | Listeners (`onInvalidate`, list journals) narrowed to candidates, falling back to snapshot comparison | Snapshot comparison only |
| Property contract | A third state (`Unset`, `Null`, `Value`): a change request against Property 0.6 | Nothing new |
| Values on the wire | Driver-specific codecs for `bigint`, `numeric`, timestamps, JSON | JSON both ways; one codec |
| Query aliases | Declared mapping objects (`Orders.alias("o")`) | Canonical paths bound by scope and slot to relational sources. Entity instances were the draft 0.2 prototype |
| Node.js | `Future` at every I/O boundary | Shared plans and the same direct `Session`, on WebAssembly with JSPI (Q-O5) |
| Schema | SQL files managed by the application | Derived from the mapping with stable ids |
| Tenant, locale, validation | Not covered | Part of the mapper |
| PostgreSQL | 18 | 19 |
| Kept from draft 0.1 | | UUID version 7 assigned by the application; the versioned root as the concurrency boundary; deferrable uniqueness for positions; keyset paging; no proxies, no flush, no second-level cache; entity classes shared with the browser; the unknown-commit outcome; a Hibernate comparison as a release gate |

## Appendix B: change log

| Draft | Date | What changed |
|---|---|---|
| 0.24 | 2026-12-08 | The ORM DDL manager's core (14.6, E-O40); header |
| 0.25 | 2026-12-08 | The browser module (14.5, E-O41); the Scala hook per revision decided (14.6, 14.2 point 17); header |
| 0.26 | 2026-12-08 | The DDL manager's backfills, hooks, live check and sbt preview (14.6, E-O42); header |
| 0.27 | 2026-12-08 | The 1.1 plan and the owner's decisions D1 to D7, D-I1 to D-I5 (14.7, E-O43), the fallback chain of 1.1 in 8.2; header |
| 0.28 | 2026-12-08 | D-I3 refined: after `en`, the language present (14.7, 8.2); WP0 as built (14.7); header |
| 0.29 | 2026-12-08 | The stack's packages WP10 to WP20 and the second pilot (A-O7, `pilot/user`, F-UP1 to F-UP17); D4 shadows every table of a declared aggregate (F-UP11, 14.7); header |
| 0.30 | 2026-12-08 | WP1 as built: windows, `distinctOn`, D4 on both databases, late rows for joins; `pairRow`, `tableBehindCte` (14.7); header |
| 0.31 | 2026-12-08 | WP10 core as built: transaction options, `transactionWith`, `RequiresNew`, hooks, time-out (14.7); header |
| 0.32 | 2026-12-08 | WP6 first part: `@Owner`, ORM007, the containment hook, loading, the save's check, `track` (14.3, 14.7); master on Property 1.1; header |
| 0.33 | 2026-12-08 | WP10 CDI step: `OrmTransactionServices`, `@RequiresNew`, `@ReadOnly`, `@TransactionTimeout`, `@IsolationLevel`, `CurrentSession.swap` (14.7); header |
| 0.34 | 2026-12-08 | WP6 second part: moves within an aggregate as an update of the parent column, G2 lines for `@Owner` (14.3, 14.7); header |
| 0.35 | 2026-12-08 | `scala-ee-orm-rs`: the REST unit of work on JAX-RS 1.1 (`OrmUnitOfWork`, `OrmSessionBinder`, `@ConsistentRead`), F-ORS-1 (14.7); header |
| 0.36 | 2026-12-08 | CDI 6.1: `CurrentSession` answers the request's unit of work, `Database.onUnitOfWork`, `SessionScopes` for the own session; WP10 complete (14.7); header |
| 0.37 | 2026-12-08 | WP7: references and owner pointers on the JSON mapper's 1.1 (`OrmJson.RefAdapter`, `@Owner`), D-W1 as built, F-W7-1 (14.7); header |
| 0.38 | 2026-12-08 | WP8: Validation 1.1's canonical paths, `UniqueKeys` for the database's unique keys (14.7); header |
| 0.39 | 2026-12-08 | WP17: `JdbcSource` over a `DataSource` (`over`, `pool`), untyped binding; siblings JSON and Servlet at 1.1.0-SNAPSHOT; F-W7-1 fixed in the mapper (14.7); F-ORS-1 fixed in JAX-RS: `OrmUnitOfWork` joins the servlet filter's unit; F-AS24: `OrmExtension` makes nothing in CDI's validation mode; header |
| 0.40 | 2026-12-08 | WP21: a client's stale version (`OrmJson.checkVersion`, `VersionRequired`, 409 and 428 in orm-rs), F-OV1 (14.7); header |
| 0.41 | 2026-12-08 | A-O14: `rs-json` (`OrmEntityLoader`, `OrmVersionCheck`, `StaleProblemsMapper`), `Session.loadedValue` and `pendingChanges`; the mapper's version hook registered by `OrmJson.configure` |
| 0.42 | 2026-12-08 | WP2 steps 1 to 4 (exact-locale terms), `OrmJson.configureClient`: the fallback chain D-I3, text types D-I4 (ORM008), the editor `Session.translations`; `UnitOfWork.current` and `OrmEntityLoader.onThread` (A-O14 without CDI) |
| 0.43 | 2026-12-08 | WP2 steps 5 to 7: the index per locale, `LocaleResolver`, the move from `hibernate-i18n` (`I18nMigration`); G2 lines for i18n; header |
| 0.70 | 2026-12-09 | F-C4-12: `StaleProblemsMapper`'s `@Inject` constructor without parameters; the ORM's beans checked by the CDI validator (`docs/ao14/report.md`) |
| 0.78 | 2026-12-22 | Live queries: `Database.live`, `onChange`, `changed`, `ChangeRelay`, the SPI `Notifications` (8.5, E-O50, `docs/live/report.md`); header. From the owner's roadmap of that day, phase 3, package 3 |
| 0.79 | 2026-12-31 | Spaces of a tenant (8.1.1, E-O51, `docs/spaces/report.md`); 8.5.2, 9; header |
| 0.80 | 2026-12-31 | A default space, `@SpaceScoped(default)`, and `Session.deleteSpace` (8.1.1, `docs/spaces/report.md`); header |
| 0.77 | 2026-12-22 | `reflectionCheck`, in the CI too: no published class file uses reflection at run time, `JdbcSource`'s `ServiceLoader` apart (10.4, E-O49); header. From the owner's roadmap of that day, phase 1, package 5 |
| 0.76 | 2026-12-22 | `SqliteJdbcSource` opens a SQLite URL through the driver itself, not `DriverManager` (`docs/sqlite/report.md`, E-O48); header |
| 0.75 | 2026-12-22 | `ormValidate` before the tests, `run` and `package` by default, cached, on Scala.js too (10.4, `docs/orm-validate/report.md`, E-O47); header |
| 0.74 | 2026-12-22 | PostgreSQL 15 to 19 instead of 19 alone (`docs/pg15/report.md`, E-O46): the assertion without `error_on_null` (5.4), the time-out before 17, the check of the server's version, the baseline (11, Q-O4); header |
| 0.72 | 2026-12-11 | WP23: conditions, orders and paths from selectors outside a query, `Pred.of`, `Sort.of`, `Sort.all`, `Paths.of`, `Paths.at`; the translation editor by selectors (7.3, 14.8, `docs/wp23/report.md`); header |
| 0.73 | 2026-12-12 | The family's security review: a cursor no page gave is an `IllegalArgumentException` (7.3), a named locale is letters, digits, `-` and `_` (8.2; E-O45); header |
| 0.71 | 2026-12-11 | WP22: the query language covers the stack's SQL, G1 to G11 but G8 (7.3, 14.8, `docs/wp22/report.md`); header |
| 0.69 | 2026-12-09 | F-C4-13: `includesAnyId`, `includesAllIds`; the `@Owner` pointer checked right after `add` in every case, a new root no session met needs `track` (`docs/wp11/report.md`, `docs/wp6/report.md`) |
| 0.68 | 2026-12-09 | F-C4-12a: the tenant's filtering CTEs of `rows(sql"…".from[T])` as `not materialized` (`docs/wp1/report.md`) |
| 0.67 | 2026-12-09 | F-C4-11: `Session.insert`, `detach`, `clear` (`docs/fc411/report.md`) |
| 0.66 | 2026-12-09 | F-C4-10: no derived foreign-key index a key or composite index of the table leads with; the earlier one dropped by the next revision (`docs/wp13/report.md`) |
| 0.65 | 2026-12-09 | F-C4-9: the translation editor shows what any save of the aggregate wrote (`docs/wp2/report.md`) |
| 0.64 | 2026-12-09 | WP9: 1.1 ready for the owner's release: 14.8, `CHANGELOG.md`, `docs/release-1.1.md`, `scripts/publish-central.ps1`, the alias `publishAllSigned` |
| 0.63 | 2026-12-09 | WP18: the move from the Hibernate schema as DDL-manager recipes (`adoptLive`, hooks that fill, convert and need approvals, `HibernateMove`), rehearsed on the laboratory's copy of `stack_hibernate` (`docs/wp18/report.md`) |
| 0.62 | 2026-12-09 | WP5, the REST entry alone: `OrmUnitOfWork` registers `OrmRest.suspension`; `spi.Waits` keeps one interceptor per key (`Waits.ServletSuspension`) |
| 0.61 | 2026-12-09 | WP5: G2 through the web stack on WebAssembly (P4-F1: `spi.Waits`, `OrmFilter.suspension`), one lease per transaction asserted (P4-F6; `docs/wp5/report.md`) |
| 0.60 | 2026-12-09 | F-C4-8: `OrmValidation.valueAccess` reads an empty `Ref` as absent, so `@NotNull` refuses it (8.3; `docs/fc48/report.md`) |
| 0.59 | 2026-12-09 | WP4: source positions in `ormValidate` findings, `ormMigrationSettings` for `ormMigrationPreview`, the plugin's scripted test (10.4, 14.6; `docs/wp4/report.md`) |
| 0.58 | 2026-12-09 | WP3: `@Generated` on owned entities, answered by the write itself (P1-F4); a variant's own `@Generated` members and owned lists and sets (3.5; `docs/wp3/report.md`). WP16: a read-only session's lazy load after another writer's save takes the current rows (D-S4, 4.2; `docs/wp16/report.md`). WP20: the E-O8 addendum (A-O13, `docs/wp20/e-o8-addendum.md`) |
| 0.57 | 2026-12-09 | WP19: `@Required` with `ValidationFailed`, `@OrderBy`, the owner key by `@Column` (F-UP8), `@References` (D-S1, F-UP3), `db.developmentMode`, a README; `Fetch` stays withdrawn (`docs/wp19/report.md`) |
| 0.56 | 2026-12-09 | WP15 step 4: `Session.elements` over a root's owned collection: element and root pairs (F-UP12), bulk update of elements and bulk delete of set elements with the roots' versions raised (`docs/wp15/report.md`); WP15 done |
| 0.55 | 2026-12-09 | WP15 step 3: bulk updates from expressions, arithmetic, subqueries on other roots (`Query.ids`, `asRefs`), `Paths.named`, native DML `Session.execute` (`docs/wp15/report.md`); header |
| 0.54 | 2026-12-09 | WP15 step 2: functions, `case`, value arrays' `holds`/`cardinality`, `isA`/`as`, typed `having`, `Fragment ++`, `Session.forceIncrement`, `Query.forShare` (`docs/wp15/report.md`); the mapper's own F-C4-5 binding checked with the ORM's; header |
| 0.53 | 2026-12-09 | The stack's port: `OrmJson.configure`/`configureClient` bind `id` and `version` under every binding mode (F-C4-5, `docs/wp7/report.md`); `@ListIndex` and `AfterLoad` of an element after its list is filled (F-C4-6, `docs/wp6/report.md`); header |
| 0.52 | 2026-12-08 | The stack's two findings: ORM009 for an ORM annotation without an instance (F-C4-2, `docs/wp13/report.md`); `JdbcSource.byDriver` and a `ServiceLoader` fallback for a driver from another class loader (`docs/wp17/report.md`); header |
| 0.51 | 2026-12-08 | Property Policy's CDI module: `OrmSharingFacts` in `scala-ee-orm-policy` (10.2), `poc-tests` without its own policy beans (`docs/pp4/report.md` 5); header |
| 0.50 | 2026-12-08 | WP13: `@Unique`, `@UniqueAcrossTenants`, composite `@Index`, `@Column(name, length, precision, scale)`, `@SchemaIds` (9); master on Reflection 1.1; extra indexes as no drift on request; widening of sizes; SQLite names a violated key; G2 line for keys; header |
| 0.49 | 2026-12-08 | WP14: lifecycle callbacks `BeforeSave`, `BeforeDelete`, `AfterLoad` (4.3); G2 line for callbacks; header |
| 0.48 | 2026-12-08 | WP15 (locks, ahead of WP13's rest at the coordinator's reorder): locking queries `forUpdate`, `skipLocked`, `noWait`, `lockTimeout`; `LockWait` for `get` and `find`; `LockNotAvailable`; the root row only; SQLite's semantics; G2 line for locks; header |
| 0.47 | 2026-12-08 | WP12b: `Deferred[T]` (3.4), columns no load selects, read on access; E-O44 (an update keeps sending every column); G2 lines for deferred values; header |
| 0.46 | 2026-12-08 | WP11b: `ListProperty[Ref[T]]` as a link table with a position column, `@OrderColumn`; SQLite skips save steps with nothing to do; G2 lines for lists; header |
| 0.45 | 2026-12-08 | WP12: codecs `LocalDateTime`, `LocalTime`, `java.math.BigDecimal`, `bytea`, `Json`; `ColumnConverter` and `@Convert`; `@JsonColumn`; `@Transient` and derived `def`s left alone; G2 lines for codecs; header |
| 0.44 | 2026-12-08 | WP11: many-to-many as link tables, `@JoinTable`, query terms `includes`/`hasAny`/`hasNone`; G2 lines for links; the user pilot's roles as references; header |
| 0.23 | 2026-12-08 | SQLite on Node.js, G2's SQLite row (14.4, E-O39); header |
| 0.22 | 2026-12-08 | SQLite on the JVM built (14.4, E-O37); the ORM DDL manager decided for 1.1 (14.6, E-O38), 14.2 point 17, 14.5 point 6; header |
| 0.21 | 2026-12-08 | Q-O17, the browser (14.5, E-O36), 14.2 point 16; a lost `@Localized` in 14.4; header |
| 0.20 | 2026-12-08 | Q-O16 decided (b) (E-O35): the dialect seam built (14.4), 14.2 point 15, the 1.1 row of 15; header |
| 0.19 | 2026-12-08 | Q-O16, SQLite beside PostgreSQL: the analysis, a dialect SPI and the options (14, 14.4); header |
| 0.18 | 2026-12-08 | The owner's decision Q-O15 (E-O34): the owner pointer `@Owner` in 1.1 (14.3), XR-O5 to Property 1.1, XR-O6 to the mapper's 1.1; 1.4 and 3.1 rule 3; 14.2 point 14; the 1.1 row of 15; header |
| 0.17 | 2026-12-08 | G3-F3, allocation (E-O32, E-O33, `docs/perf-alloc/report.md`): header; G3 and the state in 15; E-O32, E-O33 |
| 0.16 | 2026-12-08 | The owner's decision on XR-O4 (14.1; 14.2 point 13): after 1.0, in the mapper's 1.1; header |
| 0.15 | 2026-12-08 | Property Policy PP4 (E-O31, `docs/pp4/report.md`): header; `Ref.id` in 3.2; 10.2; the state in 15; E-O31 |
| 0.14 | 2026-12-08 | Phase 5 (E-O30, `docs/phase5/report.md`): header; 3.5, 8.1, 8.2 verified with what is built; the state in 15; E-O30 |
| 0.13 | 2026-12-08 | Phase 4 (E-O28, E-O29, `docs/phase4/report.md`): header; 4.3 and 4.3.1 verified with what is built; 8.3 and 8.4 verified; 10.1.3; 10.2; G2 and the state in 15 |
| 0.12 | 2026-12-08 | G3 on loopback (E-O23, E-O27, `docs/g3/report.md`): header; A-O7 verified for the client; G3 and the state in 15 |
| 0.11 | 2026-12-08 | Phase 3 on the JVM (E-O25, E-O26, `docs/phase3/report.md`): header; 9 and 10.4 verified; the state in 15 |
| 0.10 | 2026-12-08 | XR-O2 delivered and used (E-O24): header; 4.2 (loading through Property 7.9, the refresh caveat of Q-O13); 14.1; 14.2 decision 1 |
| 0.9 | 2026-12-08 | Phase 2 on the JVM (E-O21, E-O22, `docs/phase2/report.md`): header; 7.1 verified (Q-P54 decided); 7.3 verified with what is built; 14.1 XR-O1 to XR-O3 approved; new 14.2 with the owner's twelve decisions; the state in 15 |
| 0.8 | 2026-12-08 | Phase 1 on the JVM (E-O19, E-O20, `docs/phase1/report.md`): header; 3.1 rule 4, 3.4, 4.2, 4.3, 5.5 point 3, 5.6 and 8.3 verified or settled; the state in 15 |
| 0.7 | 2026-12-08 | AP0's first part (E-O16 to E-O18, `docs/ap0/report.md`): 5.4 and 11 verified on 19 (SQLSTATE 22004), A-O1 verified, G1 met, the state of AP0 in 15, XR-O2's stand-in noted in 14.1 |
| 0.6 | 2026-12-08 | Q-O13 (`LoadInBatch` on every platform) and Q-O14 (`@BatchSize` counts owners, default 1, `Ref.get` loads on access) decided as recommended (E-O15): header, 4.2, 14 |
| 0.5 | 2026-12-08 | The owner's answer to Q-O12, (b) (E-O15): loading on access with `@BatchSize`, fetch plans withdrawn (Q-O2). Header; 1.1 decisions 2, 4, 6; 1.2; 1.4; 2.1; 3.1 rule 1; 3.2; 4.2 rewritten; 4.3 (unloaded collections); 5.1; 7.2, 7.3; 10.1; 14 (Q-O2 withdrawn, Q-O7 and Q-O12 decided, new Q-O13, Q-O14, XR-O2 to Property, XR-O3 to the mapper); R-O10; G4; E-O15; Appendix A |
| 0.4 | 2026-12-08 | The owner's decisions (E-O14): Q-O1 to Q-O4, Q-O6 and Q-O8 to Q-O11 as recommended, Q-O5 as WebAssembly with JSPI; his answer to Q-O7 (collections on access, chunked) recorded and its conflict with 3.1, 1.4 and Q-O2 asked as Q-O12. Header; 1.1 decided; 2.3's Servlet row; 4.1 and 8.4 without `AsyncSession`; 10.1 to 10.1.3 and 10.2 for one direct-style API; 12; 13 (A-O3, A-O9, A-O10, R-O1, R-O3, new R-O9); 14 with the decisions and XR-O1 to the JSON mapper; 15 (G2 with JSPI, G2a merged into it); E-O14; Appendix A |
| 0.3 | 2026-12-06 | Property's canonical paths for queries and fetch plans; the execution model for Node.js (Q-O5 open); E-O11 to E-O13 |
| 0.2 | before 2026-12-06 | Aggregates, snapshots, one statement per operation, JSON wire format; experiments E-O2 to E-O7 |
| 0.1 | 2026-12-03 | The first draft (`Scala-EE-ORM-Architecture.md`), kept for Appendix A |
