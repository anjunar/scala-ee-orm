# scala-ee-orm-rs: the REST unit of work (WP10, A-O3; draft 0.35)

The provider of `docs/uow/design.md` section 5, on the stages Scala EE JAX-RS built in 1.1 (A-RS2; JAX-RS
1.1.0-SNAPSHOT, 846fd5b, its 12.7). A new module, `rs` (`scala-ee-orm-rs`), on the JVM and Scala.js, depending on
`core`, `cdi` (for the annotations of the mode) and `scala-ee-jax-rs-api`.

## What it adds

| Item | API |
|---|---|
| The provider | `OrmUnitOfWork(db, scopeOf, modeOf = OrmRest.modeOf)` or `new OrmUnitOfWork(db, scopes: SessionScopes)`: one `ContainerRequestFilter` and `RequestCompletion`, registered as an instance; `@Priority(500)`, so its request filter runs before authentication (1000) and its `beforeWrite` after the other completions |
| Request filter | after matching, opens a `UnitOfWork` in the request's scope and mode, in the property `OrmRest.UnitProperty` (the servlet filter's attribute name); does not read the body (no `@ReadsEntity`) |
| `beforeWrite` | once per unit: `unit.beforeBody(failed = status >= 400)`, so a write commits, or rolls back, before the status and the headers go out. A failing commit is thrown from there and JAX-RS answers it as the method's exception: the application's mapper, else a 500 without an entity. The second call JAX-RS makes for that answer does nothing |
| `afterCompletion` | `unit.end()`: a read's transaction rolls back, a write that never reached `beforeWrite` rolls back, the session closes; also for 204, `HEAD` and a failed write of the body |
| The mode | `OrmRest.modeOf`: the method's annotations, else its class's, else the HTTP method's. `@Transactional` (the CDI module's) makes any method a write, with `@RequiresNew`, `@ReadOnly`, `@TransactionTimeout`, `@IsolationLevel` as its options; `@ReadOnly` alone makes a POST a read; `@ConsistentRead` (new, in `orm.rs`) gives a read a transaction, `RepeatableRead` or `@IsolationLevel`'s |
| The session as a parameter | `OrmSessionBinder`, a `ParameterBinder[Session]`: `def m(session: Session, ...)`; `OrmRest.session(requestContext)` and `OrmRest.unit(requestContext)` for filters |

## Decided on the way (by recommendation, under the owner's delegation)

* **The mode's annotations are the CDI module's.** `@Transactional`, `@ReadOnly` and the options exist in
  `scala-ee-orm-cdi` as interceptor bindings; a second set in `orm-rs` would put two `@Transactional` into one
  application. `orm-rs` depends on `orm-cdi` (which brings only CDI's API) and reads their instances. A REST method
  with `@Transactional` that is also a CDI bean joins the unit's transaction (`Required`).
* **One instance, registered** (`RestApplication.builder.register(...)`), not a discovered `@Provider`: it needs the
  `Database`. With CDI a producer can hand the same instance to the builder.
* **Priority 500**, before authentication, so that an authentication filter loads its user through the request's
  session.
* **No apiCheck baseline**: the module is new in 1.1, like `sqlite` and `ddl`, so `apiCheck` does not list it.

## For JAX-RS

* **F-ORS-1, fixed in JAX-RS 1.1** (jax-rs master 8975986, C153; draft 0.39 here): behind the REST servlet a
  request's properties are now the servlet request's attributes, and a property set to `null` is removed. So the "map
  one of them" rule is gone: behind `OrmFilter(database, scopeOf)` the REST provider finds the filter's unit under the
  shared name `com.anjunar.scalaee.orm.unit` and joins it. Only the opener commits and ends a unit: the provider marks
  the units it opened itself (`…unit.opened-by-rest`) and leaves the filter's alone, so behind the filter a write
  commits after the body (the filter's rule), not before it. A resource method that asks for more than the open unit
  gives is refused with an `IllegalStateException` (a 500) before it runs, never quietly downgraded
  (`OrmRest.refusal`: a write in a read, a consistent read without the same isolation, a writable transaction in a
  read-only one, another isolation level; `@ReadOnly` and plain reads join anything; the open unit's time-out stays).
  CDI's "a second unit of work in one request" stays for a unit that cannot join (one opened beside the request's,
  `Wp10CurrentSuite`). The recommendation stands: the stack maps only the REST provider where it can, since only it
  commits before the body; both mapped is now correct, not an error.
* `beforeWrite` running a second time and `afterCompletion` without the mapped exception worked as JAX-RS's 12.7 says.

## Verification

`Wp10RestSuite` (5 cases, the laboratory, JAX-RS's in-memory floor):

| Case | Shows |
|---|---|
| write before the body | a POST answering 100 KiB through `StreamingOutput`: at its first byte the session is out of its transaction and another connection reads the new version and note; a lazy load while writing still works; the session is closed after |
| commit failure | a `beforeCommit` veto: 500, no entity (not the method's 5000 bytes), the floor's report has the failure, nothing written; a mapped one (`CommitRefusedMapper`): 409 with the mapper's entity, nothing written |
| no open transaction for reads | GET: read-only, no transaction, the scope's locale from the request; `@ConsistentRead` GET and HEAD: a transaction during the method, none after, session closed; `pg_stat_activity` shows no session idle in a transaction |
| rollback on error | a 409 response after a save, an unmapped exception after a save: both roll back |
| the mode by annotation | `@Transactional` GET writes and commits, `@ReadOnly` POST reads |

| Run | Result |
|---|---|
| `pocTests/testFull` | 28 suites, 138 cases, all passed |
| `rs/compile`, `rsJS/compile` | done |
| `pilotUser/testFull`, `pilotGallery/testFull` | 6 and 3 passed |
| `apiCheck` | PASS (fixture MiMa 3, TASTy-MiMa 3 as expected) |
| `conformanceCheck` | PASS (JVM, native image, Node.js, WebAssembly, SQLite rows) |

## Still open

* CDI 6.1 is done (draft 0.36, `docs/wp10/report.md`): `CurrentSession` answers the unit's session through
  `Database.onUnitOfWork`, independent of F-ORS-1.
* The `EntityLoader` for path parameters (XR-RS6, first row), outside this design's gate.
* A REST program on Node.js (design 10's row): the provider is synchronous and compiles for Scala.js; the run on Node.js
  follows with the conformance program.

## F-ORS-1 joined (draft 0.39)

`Wp10CurrentSuite`, "both mapped": `OrmFilter` in front of `RestServlet` with `OrmUnitOfWork` registered. One unit per
request (counted by `Database.onUnitOfWork`), the resource's session is the filter's; a GET reads; a POST commits once,
after the body (the body's writer sees the transaction open); `@ReadOnly` on a POST joins; a 409 is rolled back by the
filter; `@Transactional` on a GET and `@ConsistentRead` behind a read unit are refused with a 500 and write nothing;
every unit ended. `OrmRest.refusal`'s table is checked in the same case.
