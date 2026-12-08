# Phase 4: report

**8 December 2026 · architecture draft 0.13 · PostgreSQL 19.0, pgJDBC 42.7.13, node-postgres 8.23.1, Node.js 26.4,
GraalVM 25.0.4.1, JDK 25, Scala 3.9.0, Scala.js 1.23.0, sbt 2.1.2**

Phase 4 of the roadmap (`ARCHITECTURE.md` 15) is the ORM on its other two runtimes, Node.js linked to WebAssembly with
JSPI and a native image, and the optional integrations: validation, CDI, the JSON mapper and the servlet container. It
also closes P1-F6, the changes `save` returns. This report says what was built, what the tests show and what is left.

## 1. What was built

| Item | Where | Form |
|---|---|---|
| node-postgres | `node/NodePgSource.scala` | `NodePgSource(connectionString, max)`: a `pg.Pool` from this project's `node_modules` (14.2, decision 8), the raw type parser, named statements, `plan_cache_mode=force_generic_plan` as on the JVM (E-O19), errors mapped to `SqlFailure(code, constraint)`. The executor awaits the driver's promise with an orphan `js.await`: the direct `Session` suspends under JSPI (Q-O5) |
| The conformance program | `conformance/`, `conformance-jvm/`, `conformance-wasm/` | The Order slice's operations of G2 in one program (a model of its own, tables `c_*`), printing what it observes and never an id or a time; `conformance/golden.txt`; `sbt conformanceCheck` runs it on HotSpot, in a native image (`--no-fallback`) and on Node.js linked to WebAssembly, and compares |
| The changes of a save | `core/Changes.scala`, `Session.saveChanges`, `saveAllChanges` | `EntityChange(kind, entityType, id, path, root, entity, properties)` with `PropertyChange(property, before, after)` in the ORM's JSON form; a list element's move is the pseudo-property `position`; a deleted element's own elements go with it and are not listed. `save` and `saveAll` keep their answers (whether, how many) |
| Save observers | `SaveObserver`, `Database(observers = …)` | Called after the statement, or inside a transaction after its commit, never after a rollback; `delete` announces `Deleted` (8.4) |
| `scala-ee-orm-validation` | `validation/OrmValidation.scala` | Scala EE Validation behind the `Validator` SPI (8.3, XR-V4): `OrmValidation.validator(validator, groups*)`, `factory(customize)`, and the `TraversalPolicy` that stays in the aggregate (no `Ref` is followed) and skips what is not loaded |
| `scala-ee-orm-cdi` | `cdi/OrmExtension.scala` | `OrmExtension`: the request-scoped `CurrentSession` over the application's `Database` bean (opened on first use, closed with the request context; its client proxy generated in the module); `@Transactional` with its interceptor around `Session.transaction` (priority `LibraryBefore + 200`); `CdiSaveEvents`, the save observer that fires `Saved(session, changes)` |
| `scala-ee-orm-json-mapper` | `json-mapper/OrmJson.scala` | `OrmJson.configure` (the identity `id` for every entity), `SessionResolver` with a `ResolverPolicy` (4.3.1), `OrmJson.ref[T](accept)`, references as ids, read-only by default. `Session.findAll(descriptor, ids)` for callers that know a root class by its descriptor |
| `scala-ee-orm-servlet` | `servlet/OrmFilter.scala` | `OrmFilter(database, transactional)`: a session per request (Servlet XR-S7), the synchronous part of the chain optionally in one transaction, the session closed after the request or when its asynchronous context completes; `OrmRequest.session(request)` |
| `Session.inTransaction` | `core/Session.scala` | Whether a transaction of the session runs |

Every integration module is built for the JVM and for Scala.js; on Scala.js they are compiled, not run (P4-F3).

## 2. Tests

### 2.1 G2: three runtimes

`conformanceCheck` (E-O28): the program's 19 lines are equal to `golden.txt` on HotSpot over pgJDBC, in a native image
and on Node.js linked to WebAssembly over node-postgres. The lines cover insert with `saveAll`, load on access with
`@BatchSize` chunks, holder and element identity, a second access without SQL, edit and save in one statement, the
no-op save, the stale second writer, a locking read in a transaction and its rollback, queries, `LoadInBatch`,
`NotLoaded` after close and delete. On WebAssembly a second test runs two programs' turns interleaved: both suspend in
the driver, the second starts before the first ends, and their results are equal.

### 2.2 The integrations on the JVM

`pocTests/testFull`, 59 tests in all against the laboratory, green, judged by the log (E-O29). Phase 4 adds eleven:

| Suite | What it shows |
|---|---|
| `Phase4Suite` (2) | `saveChanges` lists the root's change and its elements' insert, change, move and delete with old and new values; observers hear a save after the statement, inside a transaction only after the commit, nothing after a rollback, and a delete |
| `ValidationSuite` (2) | A violation in the root or an owned element is thrown before any SQL; validating loads nothing and follows no `Ref` |
| `Phase4CdiSuite` (2) | In CDI's test kit: one session per request, opened on use and closed with the request context; a `@Transactional` method runs in a transaction, commits, rolls back when it throws; `Saved` events after the commit only |
| `Phase4JsonSuite` (3) | `write` with a view and references as ids; a merge uses held children by id, creates a child where the policy permits it, refuses another order's child and applies nothing then; a reference does not change through a document; `findAll` returns the held instances and loads the rest |
| `Phase4ServletSuite` (2) | On Servlet's in-memory engine: a session per request, closed after it, committed or rolled back with `transactional`; an asynchronous request keeps its session until it completes |

## 3. Findings

* **P4-F1 (open).** G2 asks for suspension *through the servlet, CDI and the resolver* with two interleaved
  requests. The interleaving is shown below the `Session` (2.1); the same through Servlet's `DirectStyle`, a
  request-scoped `CurrentSession` and `SessionResolver` on WebAssembly is not built yet. It belongs with G5.
* **P4-F2.** References in documents: the mapper's reference SPI (JSON Mapper 16.4, asked as XR-O4) does not exist, so the adapter
  writes a `Ref` as its id and reads one only where the application's `accept` permits it. A view used for input
  should leave references out; the default refuses them as `reference-read-only`.
* **P4-F3.** The integration modules link on Scala.js but run only on the JVM in this phase. The conformance program
  is the evidence for the core on Node.js.
* **P4-F4.** `@Transactional` covers the synchronous part of a method; there is no asynchronous transaction boundary
  (8.4). `OrmFilter` with `transactional` likewise covers only the synchronous part of the chain.
* **P4-F6 (open).** G2's "one leased client per transaction, released on success and failure" is not asserted on
  its own: the transaction tests pass and the pools do not run dry, which is indirect.
* **P4-F5.** The session in CDI is opened from the `Database` bean alone; the request's tenant and locale join it in
  phase 5 (8.1, 8.2).

## 4. What is left

G2's suspension through the web stack (P4-F1), its lease assertion (P4-F6) and G5 on Node.js; the reference SPI in the mapper (P4-F2); tenant,
locale, inheritance and the pilot in phase 5.
