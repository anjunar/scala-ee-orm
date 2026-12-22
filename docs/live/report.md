# Live queries (1.2)

Draft 0.78, 2026-12-22. The third package of the third phase of the owner's roadmap, "Live-Abfragen", done when two
browser windows show the same change without a reload. The design is `docs/ARCHITECTURE.md` 8.5.

```scala
val board = LiveSource.fed(new Board, mapper): board =>          // Scala EE WebSocket 1.2
  db.live:                                                        // Scala EE ORM 1.2
    val tasks = Session.current.query[Task].orderBy(_.done.asc).orderBy(_.id.asc).list
    board.update(_.tasks.setAll(tasks))
```

is all an application writes for it. The REST resource that saves a task has no line about it.

## What is new

| Where | What |
|---|---|
| `Database` | `live`, `liveIn(scope)`, `liveSettings`, `onChange`, `changed` |
| `LiveQuery` | `runs`, `refresh()`, `close()`, `isClosed` |
| `DataChange` | tables with ids, the tenant, `everything`, `render`, `parse` |
| `LiveSettings` | `atOnce` (4), `pause` (50 ms), `report` |
| `ChangeRelay` | the changes of several servers on one PostgreSQL database |
| `spi.Notifications`, `NotificationListener` | `LISTEN`, implemented by `JdbcSource` and `NodePgSource` |
| `spi.Waits.startWith` | how work begins that belongs to no request, on Node.js a turn that may suspend |

No statement of the ORM changed. A session notes its reads in `Session.run`, the one place every statement
goes through, so what a lazy load reads is noted as what a query reads.

## What was run

On Linux (x64), JDK 25, Node.js 26.8, PostgreSQL 19.0, SQLite 3.

| | Result |
|---|---|
| `LiveQueriesSuite`, the same contract on PostgreSQL and on SQLite: every way to write, by-id reads and queries, links, cascades, tenants, rollback, a commit in the middle of a run, a body that throws, `atOnce` | passed |
| `ChangeRelaySuite`, two sources with a relay each: both directions, ids, 500 ids in one transaction, rollback, tenants, a connection that the server ends, a server that starts, an unreadable message | passed |
| `pocTests/testFull` | passed |
| `conformanceCheck` with ten new lines: HotSpot, native image, Node.js on WebAssembly, each on PostgreSQL and SQLite, SQLite in the browser's worker code on Node.js | equal to the golden files |
| On WebAssembly also two relays, one of whose connections the server ends | passed |
| Scala EE Transaction with a home and a further, prepared database: told after the whole commit, not after a rollback | passed, `ormV` set to the snapshot |
| `apiCheck` against 1.1.0, `reflectionCheck` | PASS |

**In Chrome**, the tasks application of the family's template, two windows with a profile each:

* one server on SQLite: added, ticked and unticked in one window, seen in the other after 10 to 50 ms; removed by a third
  client over REST, after 18 ms; after a restart of the server both windows are live again by themselves;
* two servers on one PostgreSQL database, a window at each: added, ticked and renamed at one, seen at the other after 20
  to 95 ms;
* no page loaded a second time.

## What it costs

One virtual machine with everything on it, the update of one customer by `save`, 1,000 saves a round, medians of five
rounds; two runs. The rounds without live queries differ by a fifth among themselves, so read these as sizes only.

| Open live queries | A save |
|---|---|
| none | 400 to 570 µs |
| 1,000, each of another customer read by its id | 620 to 820 µs, no run |
| 100 lists of the table that changes | 445 to 640 µs |

The committing thread compares a change with each open query, which is what a thousand of them cost. 5,000 commits in 3
to 4 seconds were 5,600 to 8,000 runs of the hundred lists, not 500,000: what is committed while a query rests or waits
for its turn is one run.

From the end of a save to the moment the body has read the new value: median 0.6 ms, 0.9 ms for 95 of 100, where the
query was at rest.

## Limits

* By the table for a query: a list of Ada's orders runs again when Bob's change. A run that finds the same costs its
  statement, and a live model behind it sends nothing.
* Tables of described roots only. What a view, a function or another program does is told by `Database.changed`.
* A session that the body opens itself is not noted.
* States in between are not shown.
* A server that dies between its commit and its message: the others learn of it with the next change of the same data, or
  when it is back.
* PgBouncer in transaction mode carries no `LISTEN`.

Not run: Windows, Firefox, Safari, two servers on two machines.

## Found on the way

* Scala.js 1.23.0's compiler fails with a `MatchError` on `js.async(task())` where `task` is a function parameter;
  `js.async { task(); () }` compiles.
* A regular expression with `\p{L}` does not link on Scala.js below ES2018.
