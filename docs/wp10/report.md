# WP10 of 1.1: transactions, the core (A-O1; draft 0.31)

The plan's package WP10 (`ORM-1.1-PLAN.md`), its first part: the session's transactions with options, as designed in
`docs/uow/design.md` 2. The rest of WP10 (the `SessionScopes` SPI, the unit of work, `CurrentSession`) follows; the
CDI interceptor and CDI's `TransactionServices` wait for CDI's 1.1.0-SNAPSHOT (design 6).

## What it adds

| Item | API |
|---|---|
| Options | `TransactionOptions(propagation, readOnly, timeout, isolation)`; `Propagation.{Required, RequiresNew, Mandatory}`; `Isolation.{ReadCommitted, RepeatableRead, Serializable}` |
| The call | `session.transactionWith(options) { s ?=> … }`; 1.0's `session.transaction(body)` is unchanged and joins whatever runs |
| Joining | a read-write call inside a read-only transaction and another isolation level are an `IllegalStateException`; a shorter time-out tightens the deadline; `Mandatory` without a transaction is refused |
| `RequiresNew` | the body runs in a new `Session` of the same database and scope, its own transaction, closed afterwards |
| Read-only | `save`, `delete`, `deleteWhere`, `update(…).execute()` refuse before any statement |
| Hooks | `beforeCommit` (may veto: a failure rolls back), `afterCommit`, `afterRollback`, `afterCompletion(Outcome => Unit)`; outside a transaction an `IllegalStateException`; after-hooks all run, the first failure thrown with the others suppressed, the commit standing |
| Time-out | `TransactionTimedOut`, checked before each statement and before `COMMIT` on every runtime; PostgreSQL also gets `transaction_timeout` |
| `retrying` | inside a running transaction an `IllegalStateException` (it could not repeat the outer one) |

## By database

| | PostgreSQL | SQLite |
|---|---|---|
| Read-only | `set transaction read only` | `BEGIN DEFERRED` and `pragma query_only` for the transaction |
| Isolation | `set transaction isolation level …` | ignored: SQLite's transactions are serializable |
| Time-out | the session's check and `set local transaction_timeout` | the session's check |
| `RequiresNew` inside a transaction | allowed | inside a read-only one only; inside a write one refused (the inner one would wait for the outer one's write lock, design 7); with one connection (the browser) refused |

The dialect SPI gains `begin(options)`, `end(options)` and `requiresNewInside(outerReadOnly)`; the connection SPI
`ConnectionSource.singleConnection` and `DbConnection.beginReadOnly()`. All are concrete, so 1.0's implementors keep
working.

## The unit of work (design 3, 4)

| Item | API |
|---|---|
| Scopes | `trait SessionScopes { def current: SessionScope }`, `SessionScopes.fixed(scope)` |
| Modes | `WorkMode.Read` (read-only session), `ConsistentRead(isolation)` (read-only transaction until the end), `Write(options)` (transaction until `beforeBody`); `WorkMode.byMethod("GET")` |
| The unit | `new UnitOfWork(db, scope, mode)`: the session opens at once; `beforeBody(failed)` commits a write or rolls it back; `end()` ends a read's transaction, rolls back a write that never reached `beforeBody`, closes the session |
| The servlet filter | `OrmFilter(db, scopeOf, modeOf = OrmFilter.byMethod)` opens a unit per request: a write commits after the chain when the status is below 400, else rolls back; `OrmRequest.unit(request)`. `new OrmFilter(db, transactional)` of 1.0 is unchanged |

The session gained `openTransaction(options)` and `endTransaction(commit, failure)` (both `private[orm]`), which the
body-bound `transaction` now uses too, so a unit can hold a transaction across calls.

**Decided on the way** (by recommendation): the default time-out of 30 s for a request that suspends (design 8) is the
REST provider's business, not a `Database` parameter: only `scala-ee-orm-rs` sees a suspension, and it can tighten
the deadline then by joining with a `timeout`. `Database`'s constructor stays as in 1.0.

## CDI (design 6.2, 6.3; on CDI 1.1.0-SNAPSHOT, 0c35f14)

| Item | API |
|---|---|
| Options | `@RequiresNew`, `@ReadOnly`, `@TransactionTimeout(seconds)`, `@IsolationLevel(Isolation.…)` beside the unchanged `@Transactional`, on the method or its class; interceptor bindings, so the one interceptor reads them from the call's bindings |
| `@RequiresNew` | the call runs in a new session and transaction; `CurrentSession.get` answers it during the call (`CurrentSession.swap`, a concrete trait member the client proxy forwards), then the request's again |
| Transactional observers | `OrmTransactionServices`, the one `TransactionServices` bean (`@Singleton`, added by `OrmExtension`): `BeforeCompletion` from `beforeCommit` without a veto, `AfterSuccess` from `afterCommit`, `AfterFailure` from `afterRollback`, `AfterCompletion` from `afterCompletion`, which alone hears an unknown outcome; active while the request's session (or a `@RequiresNew` call's) is in a transaction, without opening one to ask |

An application that declares a `TransactionServices` bean of its own beside the ORM's meets CDI's C209.

`Wp10CdiSuite` (4 cases): the phases' order on commit and rollback and at once without a transaction; a failing
`BeforeCompletion` and `AfterSuccess` observer break no commit; an unknown outcome reaches `AfterCompletion` only; a
`@RequiresNew` call's own session, kept when the caller rolls back, and `@ReadOnly` refusing a save.

**Still open in WP10:** nothing. `scala-ee-orm-rs` is built (`docs/orm-rs/report.md`, draft 0.35), and CDI 6.1 below (draft 0.36).

## CDI 6.1: `CurrentSession` and the request's unit (draft 0.36)

| Item | API |
|---|---|
| The unit's session | `CurrentSession.get` answers the session of the request's `UnitOfWork`, read-only when the unit reads, whether the servlet filter or the REST provider opened it. `CurrentSession.unit` names it |
| How it is found | `Database.onUnitOfWork(listener)` (new, core) hears every unit as it opens, on the request's own execution. `OrmExtension` registers one at `AfterDeploymentValidation`: it attaches the unit to the `CurrentSession` of the request context active then. It needs neither the servlet request's attributes nor the REST request's properties, so F-ORS-1 does not touch it |
| Without a unit | the request's own session as in 1.0, now in the scope of the application's `SessionScopes` bean where one exists (`RequestSession(database, scope)`; 1.0's constructor kept) |
| Errors | `get` after the unit ended: `IllegalStateException` ("the request's unit of work has ended"); outside a request context: CDI's `ContextNotActiveException`; a second unit in one request while the first runs (both integrations mapped): `IllegalStateException` naming the cause, and the second unit is rolled back and closed; a unit outside a request context (a job) is left alone |

**Decided on the way** (by recommendation): a request without a unit keeps 1.0's own session rather than failing, since
an error there would break every 1.0 application that uses `CurrentSession` without a unit filter. The `Database` bean
is made at `AfterDeploymentValidation` to register the listener, so it must be `@Singleton` or `@ApplicationScoped`, as
8.3 already says; an application without a `Database` bean is left as it is. `UnitOfWork`'s constructor now rolls back
and closes its session when a listener fails (before, a failure after `openTransaction` left the connection pinned).

`Wp10CurrentSuite` (4 cases): the servlet filter's unit (GET read-only and the same session; POST through
`CurrentSession` commits; `get` after the unit's end is refused); the REST provider's unit (GET and POST, the same
session, committed); no unit (own session, `SessionScopes`' locale, closed with the request context; outside a request
`ContextNotActiveException`; a job's unit left alone); two units in one request refused.


## Decided on the way

**The name `transactionWith`** (design 2.1, by recommendation under the owner's delegation): the first test run had
`transaction(options)(body)` as an overload of 1.0's `transaction(body)`. A body ending in `throw` has the type
`Nothing`, which conforms to `TransactionOptions`; Scala picked the overload with options, ran the body as its
argument outside any transaction, and two tests committed rows that should have rolled back. A name of its own closes
that trap.

## Verification

| Run | Result |
|---|---|
| `Wp10PostgresSuite`, `Wp10SqliteSuite` (one abstract suite, six cases on both databases) | 12 passed |
| `Wp10ServletSuite` (the unit filter; a unit by itself) | 2 passed |
| `Wp10CdiSuite` (observers and options) | 4 passed |
| `pocTests/testFull` (with WP6) | 131 passed |
| `pilotUser/testFull`, `pilotGallery/testFull` | 6 and 3 passed |
| `apiCheck` (MiMa and TASTy-MiMa against `1.0.x`) | PASS |
| `conformanceCheck` (JVM, native image, Node.js, SQLite rows) | PASS |

## F-AS24 (the stack's audit, draft 0.39)

`OrmExtension.units`, at `AfterDeploymentValidation`, made the `Database` bean and the `CurrentSession` client proxy,
which CDI refuses in validation mode (`cdiValidate`, C192): every application with a `Database` bean failed its
validation. CdiTestKit runs in `Run` mode and never met it. The observer now does nothing unless
`beanManager.bootstrapMode == BootstrapMode.Run`; the other observers only declare a type and beans. `Wp10CurrentSuite`
runs CDI's validator (`Validation.runSelected`) on the extension with the `@Singleton` producer `OrmDatabases`: no
error, no C192 (and with the guard removed the case fails with C192).
