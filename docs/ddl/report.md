# The ORM DDL manager, its core (14.6; draft 0.24)

The owner decided on 2026-12-08: a tool like the application's `hibernate-ddl-manager`, in 1.1, for PostgreSQL and
SQLite, the browser included ("In 1.1 mit SQLite/Browser"). ORM 1.0 keeps the schema module of 9.

## Modules

| Module | Platforms | What |
|---|---|---|
| `scala-ee-orm-ddl` | JVM, Scala.js | `DdlManager` (preview, migrate, history), `Planner` (ops, risks, refusals), `Model` (canonical JSON, `Sha256`), `DdlBackend` and `PostgresDdl` |
| `scala-ee-orm-sqlite` | JVM, Scala.js | `Sqlite.ddl` (`SqliteDdl`): native `ALTER TABLE` where SQLite has it, rebuilds otherwise |

It runs over the database's `ConnectionSource`, with no catalogue reading, so the same code runs on the JVM, on Node.js
and in the browser's worker.

## How a migration runs

1. On the migration's connection the backend prepares (SQLite: `pragma foreign_keys = off`). Then `BEGIN` and the
   lock: PostgreSQL's advisory lock, SQLite's `BEGIN IMMEDIATE`.
2. The history `orm_schema_history` is read and checked: revisions 1 to n, each model's SHA-256 the recorded
   fingerprint, each previous fingerprint the one before. Otherwise `HistoryBroken`.
3. The decision:
   * No history and no table of the target: create. The tables exist without a history: blocked, unless
     `adoptExisting` (revision 1 as it is) or `discardIfBlocked`.
   * The last model's fingerprint is the target's: nothing.
   * `acceptManualMigration` names the target's fingerprint: record it without DDL.
   * Otherwise the plan from the last model (`Planner`). Tables and columns are matched by stable id, else by name;
     constraints and indexes by definition.
4. Blockers:
   * refused changes: a type other than `integer` to `bigint`, or a changed primary key
   * missing approvals for drops (`drop:t`, `drop:t.c`)
   * a required column without a default for a table with rows (no backfill yet)

   With `discardIfBlocked` (data that are a cache), the model's tables are dropped and the target's created.
   Otherwise `MigrationRefused` is thrown, and nothing is changed.
5. The statements run, the history gets its row, and the backend checks (SQLite: `foreign_key_check`). Then `COMMIT`;
   on any failure, `ROLLBACK`.

`preview` decides the same way without a lock and without a change.

## SQLite's rebuild

SQLite's `ALTER TABLE` can rename tables and columns, add columns, and drop columns. A change of nullability, default
or constraint, or a required column without a default, rebuilds the table in five steps:

1. create `__orm_rebuild` with the target's definition
2. copy the kept columns from the old table
3. drop the old table
4. rename `__orm_rebuild`
5. create the indexes again

A renamed table is renamed first, natively, so that other tables' foreign keys follow it.

## Verification

`DdlPostgresSuite` (the laboratory) and `DdlSqliteSuite` (a file under `target/sqlite`) run the same 4 tests. Their
subject is `ddl_note` in four versions of its class, `NoteV1` to `NoteV4`.

* **The model:** its JSON round trip, SHA-256 of `abc`, and the plan from V1 to V2. That plan renames a column by
  stable id, widens a type, sets not null, adds a column, creates an index and drops a column.
* **Create and migrate:** creation and no change. The drop is refused without its approval, and the history stays at
  revision 1. With the approval the migration succeeds: on SQLite it rebuilds the table for `set not null`, the rows
  are kept, and a `Long.MaxValue` is stored and queried.
* **Blocked changes:** a required column for a table with rows, and a refused type. The cache case is discarded: an
  empty table at revision 3.
* **History and adoption:** a manual migration accepted by fingerprint, a tampered history detected, and adoption
  without a history.

On top of these: 97 tests in `pocTests` and the pilot's together, and `ormValidate` OK.

## Not yet (14.6)

* backfills, declarative, with a checksum
* the live database checked against the model (PostgreSQL's `Catalog`; a reader of SQLite's pragmas)
* the sbt preview task
* the Scala hook per revision, decided by the owner on 2026-12-08 ("oh ja"): code keyed by revision and its own id, run
  in the migration's transaction after the DDL, recorded with a checksum like a backfill
