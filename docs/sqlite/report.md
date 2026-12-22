# SQLite on the JVM (Q-O16, 1.1 line; draft 0.22)

SQLite beside PostgreSQL, the first platform of 14.4's order: the JVM over `org.xerial:sqlite-jdbc` 3.54.1.0 (from Maven
Central into the Coursier cache). Node.js (`node:sqlite`), G2's SQLite row, the schema module (the ORM DDL manager of
14.6) and the browser (14.5) follow.

## What is built

| Part | Where | What |
|---|---|---|
| Write steps in the SPI | `core/…/core/Dialects.scala`, `Session.executeSteps` | `AggregateStatements.insertSteps` and `updateSteps`: a save as several statements, each a `WriteStep(sql, check)`. `WriteCheck.Roots`: a row `[id, version, generated…]` per written root, none is stale, fewer is a stale root of `saveAll` (named); `WriteCheck.Count(k)`: as many rows as the JSON array of parameter `k`, else `AggregateDamaged`. The steps run in one transaction (the caller's, which then becomes rollback-only, as after PostgreSQL's assertion). PostgreSQL's lists stay empty: its one statement with the assertion inside is unchanged |
| Query leaves | `core/…/core/QueryCompiler.scala` | `SqlQueryCompiler` with the dialect's leaves (parameters and casts, `json_build_array`, `::text`, `ilike`, `isIn`, a localized assignment, a counted bulk write); `PostgresQueryCompiler` is it as it was. `Compiled.countRows`: a bulk write's count is its number of rows (no DML in a CTE) |
| Booleans | `Codec.Bool` | Also read from `0`/`1` |
| The dialect | `sqlite/…/Sqlite.scala`, `SqliteStatements.scala`, `SqliteQueryCompiler.scala` | `Sqlite.dialect`; statements with `json_each` and `->>` over the same JSON parameters; `?n`; DDL as `STRICT` tables; extended result codes as failures |
| The driver | `sqlite-jdbc/…/SqliteJdbcSource.scala` | A pool of connections to one file: `foreign_keys`, WAL, `busy_timeout`, `case_sensitive_like`, transactions `IMMEDIATE`; `Session.rows` answers JSON objects built from the result's column names |

## Storage

| Mapping | SQLite column | Note |
|---|---|---|
| `UUID`, `String`, enum, `LocalDate` | `text` | |
| `Int`, `Long`, `Boolean` | `integer` | a boolean as 0 or 1 |
| `Double` | `real` | |
| `BigDecimal` (`numeric`) | `text` | exact; the number's own JSON text is stored. Queries compare, order and select it as `real` |
| `Instant` | `text` | `yyyy-MM-ddTHH:mm:ss.fffffffffZ`, nine digits, so that text order is time order; `@Generated` from `strftime` |
| value arrays, maps, `@Localized` | `text` (JSON) | `json_set`/`json_remove` change one locale |

## Differences from PostgreSQL, and why

* **A save is several statements** in one transaction; the assertion of 5.4 is the session's check of each step's
  rows. The guarantee is the same: a child of another aggregate, a forged owner or a row changed behind the root's back
  changes a count, and nothing of the save stays. A child statement accepts only owners reachable from the guarded
  roots at the time it runs.
* **Locking load:** SQLite has no row locks. Every transaction begins `IMMEDIATE`, holding the database's one write
  lock from its start; the lock statement only finds the root.
* **No unique key on a list's positions:** SQLite checks a unique key row by row, so a reorder in one statement would
  trip it; PostgreSQL's key is deferrable. The diff keeps positions distinct.
* **`like` is case-sensitive** through `pragma case_sensitive_like` (deprecated in SQLite but working); `ilike` compares
  `lower` of both sides.
* **No stable-id comments:** SQLite has none; the ORM DDL manager's history will carry the ids (14.6).

## Verification

* `SqliteSuite` (13 tests, `pocTests`): the schema (`STRICT`, foreign keys on); an insert at every level with the
  generated instant; load on access, `@BatchSize`, `Ref.get`; the diff as steps and an empty second save; a reorder;
  arrays and maps as JSON; stale; a line deleted behind the root's back (`AggregateDamaged`, undone); a line moved to
  another order (`AggregateDamaged`, undone); `saveAll` all or nothing with the stale root named; delete with cascade
  and `StillReferenced`; a transaction with a locking load and its rollback; G4's shapes (where, `like`, `ilike`,
  `isIn`, a path through a reference, order, keyset pages, a projection, a bulk update, `Session.rows`, `deleteWhere`).
* PostgreSQL unchanged: 73 tests in `pocTests`, the pilot's 3, `conformanceCheck` PASS on the JVM, WebAssembly and the
  native image; `sqliteJS` compiles.

## Node.js and G2 (draft 0.23)

* `scala-ee-orm-sqlite-node`: `NodeSqliteSource` over `node:sqlite` (built into Node.js; this machine has 26.4 with
  SQLite 3.53.2). Its API is synchronous, so a program linked to plain JavaScript runs the direct-style `Session`; no
  JSPI. Connections to one file as on the JVM (foreign keys, WAL, busy timeout, `case_sensitive_like`, `BEGIN
  IMMEDIATE`), statements prepared once per connection; `node:sqlite` refuses more parameters than a text names, so
  the source binds up to the text's highest `?n`. Failures by SQLite's extended code (`errcode`), named as on the JVM.
* G2's SQLite row: `conformanceCheck` runs the conformance program in SQLite on the JVM (`jvm-sqlite`), in the native
  image (`native-image-sqlite`; sqlite-jdbc's JNI library loads there) and on Node.js linked to JavaScript
  (`node-sqlite`, the project `conformanceJs`), each against `conformance/golden-sqlite.txt`. That file differs from
  PostgreSQL's only in the statement counts of the two saves: 4 and 10 steps where PostgreSQL sends 1.
* Result: PASS for all six runs (PostgreSQL on the JVM, WebAssembly and the native image; SQLite on the JVM, the native
  image and Node.js).

## A second class loader (draft 0.76)

Two modules with suites on SQLite in one sbt JVM (the examples of Scala EE Docs): the first test of the second suite
failed with "No suitable driver found for jdbc:sqlite:…", and the tests after it passed. `DriverManager` looks for
drivers once per JVM, for the first class loader that asks. For a caller from another class loader it tries each known
driver's class there, which loads and so registers that loader's own driver, but too late for the call that did it. Two
applications in one server have the same arrangement. pgJDBC had it in 1.1 (`docs/wp17/report.md`).

* `SqliteJdbcSource` gives a `jdbc:sqlite:` URL to `org.sqlite.JDBC`, which the module is compiled against, and does not
  ask `DriverManager`. `JdbcSource`'s way, `DriverManager` first and `ServiceLoader` after it, is not needed: there is
  one driver, and its class is known.
* A URL of another kind, such as a wrapping driver's, is `DriverManager`'s as before, and so is its failure.
* `SqliteDriverSuite` (`pocTests`, no server): the source and the driver loaded once more in a class loader of their own;
  its first connection failed before the change. A URL that no driver takes still fails with `DriverManager`'s words.
