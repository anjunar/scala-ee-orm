# WP15: row locks on queries and loads (1.1, A-O8 in part)

Draft 0.48, 8 December 2026. Asked by the coordinator at 21:40Z: the locks of WP15 before the rest of WP13 (parked
green on the local branch `wp13-keys`), because the stack needs them from mail onward: 17 modules use
`PESSIMISTIC_WRITE` on queries with conditions, order and limit (mail's worker takes "the next ready message … order
by … limit 1 for update"; gates, rate limits, open messages by origin). The query language's other gaps of WP15 (D-S5:
bulk statements on owned tables, native DML, `Fragment ++`, `case`, `cast`, `coalesce`, …) are not part of this step.

## What is built

| Piece | Where |
|---|---|
| `LockWait`: `Wait`, `NoWait`, `SkipLocked`, `Timeout(limit)` | `api/…/Locks.scala` |
| `LockNotAvailable(entity, cause)` | `api/…/Exceptions.scala` |
| `Query.lock(wait)`, `forUpdate`, `skipLocked`, `noWait`, `lockTimeout(d)` | `core/…/Queries.scala` |
| `Session.get(id, wait)`, `Session.find(id, wait)`; `get(id, lock = true)` is `get(id, LockWait.Wait)` | `core/…/Session.scala` |
| `QueryCompiler.lockedIds` (concrete in the trait, new in 1.1), `Dialect.lockWait`, `Dialect.lockTimeout`, `FailureKind.LockNotAvailable` (PG `55P03`) | `core/…/Dialects.scala`, `spi/Dialect.scala` |
| `AggregateStatements.lock` answers the root's version (was its id) | `Statements.scala`, `SqliteStatements.scala` |
| Tests: `Wp15Suite` (8 tests, PG and SQLite); G2 line `locks:` on every runtime | `poc-tests`, `conformance` |

## Decisions (mine, recorded)

1. **Two statements, as the locking load.** A locking query sends `select id || ':' || version from … where … order
   by … limit n for no key update of r [nowait | skip locked]`, then loads the roots it answered with `loadRoots`. One
   statement would read the owned to-one rows and the children from the snapshot before the wait, the fault E-O3
   showed for the locking load; the second statement starts after the locks. The answer keeps the locking statement's
   order.
2. **`FOR NO KEY UPDATE OF r`**, the save's own lock: a row inserted elsewhere with a foreign key to the root does not
   wait (Hibernate 7 on PostgreSQL renders `PESSIMISTIC_WRITE` the same way). `OF r`: joins of a query's paths are
   not locked.
3. **The root row only.** The aggregate's other tables are not locked: every save updates the root row, so the root's
   lock orders all writers of the aggregate, and the version guard covers the rest. A bulk `deleteWhere` or `update` on
   owned rows does not take the root's lock; locking the root first is the application's step there.
4. **Where a lock is allowed.** In a transaction that may write. Outside one, in a read-only transaction
   (`TransactionOptions(readOnly = true)`, the `Read` unit of work) and in a read-only session the call is refused with
   `IllegalStateException` before any statement. `count`, `page` and `distinctOn` refuse a lock
   (`UnsupportedOperationException`): they would lock nothing useful, or PostgreSQL refuses `FOR UPDATE` with
   `DISTINCT`.
5. **`NoWait` and `Timeout`.** PostgreSQL's `nowait`; a time-out sets `lock_timeout` for the one statement
   (`set_config(…, true)`) and restores the value it read. Both fail with SQLSTATE `55P03`, which the session reports as
   `LockNotAvailable` and which leaves the transaction rollback-only (PostgreSQL aborted it): retry in a new one.
6. **`SkipLocked` on a single root** is `find(id, LockWait.SkipLocked)`: `None` when another transaction holds the
   row. `get` refuses it (`IllegalArgumentException`), because `NotFound` would be wrong for a row that exists.
7. **A held root.** The locking statement answers the version. If the session already holds that root at another
   version, the call is `StaleAggregate`: its copy (with possible local edits) is older than the row it just locked,
   and answering it would lose the other writer's change at the next save anyway. Lock before loading, or use a fresh
   session.
8. **SQLite.** No row locks: a transaction that may write holds the database's write lock from `BEGIN IMMEDIATE`, so
   no other writer holds any row. The lock clause is left out; every `LockWait` answers the matching rows,
   `SkipLocked` skips nothing, `NoWait` never fails, and the waiting happens at the transaction's start (the source's
   busy time-out). Three workers on threads never take a job twice (tested).

## Behaviour after a wait (PostgreSQL, READ COMMITTED)

A waiter re-checks the locked row's condition after the holder commits; a row that no longer matches is left out and
the scan goes on to the next one, so `limit 1` takes the next ready job. The order is the one computed before the wait.
`Wp15Suite` shows: four workers with `skipLocked` take 40 jobs, none twice, all of them, shared between the workers;
three workers with `forUpdate` serialise, take none twice and all 12 (no worker stops early on an empty `limit 1`, three runs); a waiter with `forUpdate` returns after the holder's
commit (≥ 250 ms in the test) with the holder's name, both steps and version 1, root and children after the wait.

## Tests

`Wp15Suite` (8): refusals (no transaction, read-only transaction, read-only session, `count`, `get` with
`SkipLocked`); the statement's text; four `skipLocked` workers; three `forUpdate` workers; a waiter reading the
holder's committed aggregate; `noWait`, `get(…, NoWait)` and a 200 ms time-out as `LockNotAvailable`, `find` and a
query skipping the held row, the time-out restored; a held older copy as `StaleAggregate`; SQLite's modes and three
workers. G2: `locks: outside a transaction refused yes; took 1 in 2; again in 1, the same instance true; noWait finds
true` on all seven runtimes (JVM, Wasm, native image, on PostgreSQL and SQLite, Node.js, the browser module's Node row).

## The stack's migration path (from `platform/orm/Locks.scala`)

The stack's stand-in locks ids one by one with `get(id, lock = true)` and runs the query again over the locked ids.

| Stand-in | With WP15 |
|---|---|
| `Locks.first(query)` | `query.forUpdate.limit(1).list.headOption`; for a queue's worker `query.skipLocked.limit(1).list.headOption`, which neither waits nor needs the stand-in's rounds |
| `Locks.all(query)` | `query.orderBy(_.id.asc).forUpdate.list` where two transactions may lock overlapping sets (the stand-in's id order against deadlocks); otherwise `query.forUpdate.list` in the query's order |
| `Locks.byId[T](id)` | `s.find[T](id, LockWait.Wait)` |
| JPA `PESSIMISTIC_WRITE` with `jakarta.persistence.lock.timeout = 0` | `.noWait`; with a positive time-out `.lockTimeout(d)` |
| JPA `-2` (`SKIP_LOCKED`) | `.skipLocked` |

The stand-in's note "a root this session already holds keeps its local state" becomes `StaleAggregate` when the held
copy is older than the row. The stand-in can go once the stack's ORM dependency is 1.1.0-SNAPSHOT with this commit.

## Step 2: the query language's gaps and the last lock modes (2026-12-09)

Built on the branch `wp15-query`; its first part (531354d) reached master early, for the stack.

| Gap (D-S5, F-UP9, F-UP14) | Built |
|---|---|
| `trim`, `length`, `lower`, `concat`, `coalesce`, `cast[V](e, sqlType)`, `when(…).when(…).otherwise(…)` | functions and `case` in conditions, projections and orders; SQLite's `cast as integer/real/text` |
| a value array's membership and size | `holds(v)` (PostgreSQL `= any`, SQLite `json_each`), `cardinality` (`cardinality`, `json_array_length`) |
| a condition on the discriminator | `isA[V]` on a root or on an owned entity reached through `each`: the hierarchy's discriminator `in` the values of `V` and its subclasses; outside a hierarchy a `MappingException` |
| a path into a variant's member | `as[V](v => …)`: the discriminator and the condition on `V`'s own members |
| typed `having` | `having` on `Projection` and `Projection2` |
| fragments that compose | `Fragment ++`, `Fragment.empty`, `Fragment.join` |
| `forceIncrement` | `Session.forceIncrement(root)` and `forceIncrementAll`: one guarded `update … set version = version + 1 … returning`, `StaleAggregate` where stale or gone, the snapshot's version raised so local edits save at it, put back on rollback; inside a transaction the row's lock is held to its end (JPA's `OPTIMISTIC_` and `PESSIMISTIC_FORCE_INCREMENT` alike) |
| a shared lock | `Query.forShare` (`for share of r`, JPA's `PESSIMISTIC_READ`), with `noWait`, `skipLocked`, `lockTimeout`; `forUpdate` and `forShare` keep a wait chosen before them |

The user pilot uses `isA`, `as` and `++` instead of its raw SQL (`User.expiredRegistrationIds`,
`TwitchCredential.byTwitchId`, `WebAuthnCredential.registered`, `FlowToken`'s concatenation).

Decisions (mine): `isA` and `as` refuse a class outside the hierarchy at compile time (`V <: E`) and a path outside a
hierarchy at run time; a forced version is no change, so no save observer hears of it; `forceIncrement` takes only a
root the session read (a new one has no version to raise).

Tests: `Wp15QuerySuite` (functions, arrays, having; PostgreSQL and SQLite), `Wp15HierarchySuite` (`isA` and `as` on
`Shape` and `Form.fields`, the refusal; both databases), `Wp15ForceSuite` (`forceIncrement` with a stale copy and a
rollback on both databases; `forShare` beside a second sharer and against `noWait.forUpdate`).

## Step 3: D-S5's rest (2026-12-09)

| Item (D-S5, A-O8) | Built |
|---|---|
| bulk updates beyond constants | `Assign` takes an expression over the row: `set(i => i.qty := i.qty.col + 10)`; the expression reads the updated row (`t`) only, a path through a reference is refused |
| arithmetic | `+`, `-`, `*`, `/` on any expression, with a value or another expression (`Expr.Op`), typed by the side with a column |
| subqueries on other roots | `Query.ids` (`SubQuery[UUID]`) and `Query.asRefs` (`SubQuery[Ref[T]]`), compared with `isIn` on a path or an expression: `o.customer isIn s.query[Customer].where(…).asRefs`; uncorrelated, compiled by the other root's compiler with its parameters numbered after the outer ones; a limit or offset is refused |
| a path from a member's name | `Paths.named[T, V]("member", …)`: an `Expr[V]` at the root, through embedded classes and owned to-one entities, usable beside a lambda's paths in one clause; `like`/`ilike` on any text expression; an unknown name fails when the query compiles |
| native DML | `Session.execute(sql"…")`: one `insert`, `update` or `delete` of the application's, answers the count (PostgreSQL wraps it in a `with … returning 1`, SQLite counts the rows of `returning 1`); no version, snapshot or observer is touched; a tenant-scoped table refused in a tenant's session; refused in read-only sessions and transactions |

Tests: `Wp15QuerySuite` (four more cases: expressions in a bulk update with the version raised, arithmetic in a
projection, subqueries by ids and by references, named paths, native DML and its read-only refusal; PostgreSQL and
SQLite).

## Step 4: the elements of an owned collection (2026-12-09)

`s.elements[T, E](_.collection)` (class `Elements`) is a statement over a root's own owned collection (a set, a list
or an owned to-one entity), its lambdas taking the root and the element (slots 0 and 1, the element at `s1`, linked by
the owner column; tenant and variant conditions as everywhere):

| Use | Built |
|---|---|
| F-UP12 | `where((u, e) => lower(trim(e.value.col)) === key).list` answers `(root, element)` pairs: one statement for the ids (ordered as asked, then by root and element id; `limit`, `offset`), then the roots loaded as a query loads them, the element being the instance in its root's collection |
| bulk update of elements | `set((_, e) => e.qty := e.qty.col * 10).where(…).execute()`: values or expressions over the element's own row; the versions of the roots whose elements match rise in the same statement on PostgreSQL (`with m as (…), v as (update root …), w as (update element … returning 1)`), in two statements of one transaction on SQLite (versions first) |
| bulk delete of elements | `delete()`, for an owned set only (with what the elements own, by cascade); a list would keep gaps in its positions and a to-one entity is removed by saving its root, so both are refused |

Refused as model errors: a collection that is not a member of the root itself, an assignment to the root's or another
table's column, an expression reading the root, `delete` of a list. Not in a read-only session or transaction.

Tests: `Wp15ElementSuite` (PostgreSQL and SQLite). The user pilot's `EMail.withSignInCredentials` (F-UP12) is one
element query now, and `PasswordCredential.uniqueForReset` follows from it (`pilot/user/user.patch` regenerated for
`EMail.scala`).

## Not in this step

* Locks on projections (`select`) and joined queries (`Query2`): the stack's lock whole roots.
* Elements of elements (an owned collection below an owned entity) in `elements(…)`: reach them through `exists` on
  the root; none of the stack's queries needs them.
* `union`: stays with `sql"…"` (D-S5).