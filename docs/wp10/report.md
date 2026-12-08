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
| `pocTests/testFull` | 116 passed |
| `pilotUser/testFull`, `pilotGallery/testFull` | 6 and 3 passed |
| `apiCheck` (MiMa and TASTy-MiMa against `1.0.x`) | PASS |
| `conformanceCheck` (JVM, native image, Node.js, SQLite rows) | PASS |
