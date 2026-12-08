# The ORM DDL manager (14.6; drafts 0.24 and 0.26)

The owner decided on 2026-12-08: a tool like the application's `hibernate-ddl-manager`, in 1.1, for PostgreSQL and
SQLite, the browser included ("In 1.1 mit SQLite/Browser"). ORM 1.0 keeps the schema module of 9.

## Modules

| Module | Platforms | What |
|---|---|---|
| `scala-ee-orm-ddl` | JVM, Scala.js | `DdlManager` (preview, migrate, history, steps, drift), `Planner` (ops, risks, refusals), `Model` (canonical JSON, `Sha256`), `Backfill`, `Fill`, `Hook`, `Drift`, `DdlBackend` and `PostgresDdl` |
| `scala-ee-orm-schema` | JVM, Scala.js (since 0.26) | `Catalog`, which the live check reads on PostgreSQL |
| `scala-ee-orm-validator`, `sbt-scala-ee-orm` | JVM, sbt | `ormMigrationPreview` |
| `scala-ee-orm-sqlite` | JVM, Scala.js | `Sqlite.ddl` (`SqliteDdl`): native `ALTER TABLE` where SQLite has it, rebuilds otherwise |

It runs over the database's `ConnectionSource`, so the same code runs on the JVM, on Node.js and in the browser's worker
(G2's browser page adopts its schema with it, the live check included).

## How a migration runs

1. On the migration's connection the backend prepares (SQLite: `pragma foreign_keys = off`). Then `BEGIN` and the
   lock: PostgreSQL's advisory lock, SQLite's `BEGIN IMMEDIATE`.
2. The history `orm_schema_history` is read and checked: revisions 1 to n, each model's SHA-256 the recorded
   fingerprint, each previous fingerprint the one before. Otherwise `HistoryBroken`.
   It also holds, per revision, the backfills and hooks it ran or skipped (`steps`: kind, id, checksum, ran).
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
   * a required column without a default for a table with rows, or a column set `not null` that holds nulls, without a
     backfill
   * a backfill or hook recorded with another checksum
   * the live database differs from the last applied model (or from the target, for an adoption or a manual migration),
     unless `checkLive = false`

   With `discardIfBlocked` (data that are a cache), the model's tables are dropped and the target's created.
   Otherwise `MigrationRefused` is thrown, and nothing is changed.
5. The statements run (with the backfills' values), then the hooks, then the history gets its row, and the backend
   checks (SQLite: `foreign_key_check`). Then `COMMIT`; on any failure, a hook's included, `ROLLBACK`.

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

## Backfills, hooks, the live check (draft 0.26)

```scala
val options = MigrationOptions(
  backfills = Seq(Backfill("extra-from-body", "ddl_note", "extra", Fill.concat(Fill.text("was "), Fill.column("body")))),
  hooks     = Seq(Hook("level-of-alpha", "1", ctx =>
    ctx.execute(s"update ddl_note set level = 7 where body = ${ctx.placeholder(1)}", "alpha"))))
new DdlManager(db, Sqlite.ddl).migrate(options, Reflection.of[Note])
```

* **A backfill** gives the rows a value where a column becomes required:
  * a new required column of a table with rows: every row
  * a column set `not null`: the rows that hold null

  The value is declarative (`Fill`: text, integer, boolean, another column in the target's names, `coalesce`, `concat`),
  so it renders on both databases. PostgreSQL adds the column nullable, updates it and sets it `not null`; SQLite selects
  the value in the rebuild, reading the old table. A backfill the plan does not need is ignored. One that is used is
  recorded with its id and the checksum of its rule: it is not used again, and a recorded id with another rule blocks.
* **A hook** (the owner's "oh ja") is code for what a backfill cannot say.
  * When it runs: after the DDL, inside the transaction, with the revision, the models before and after, and
    `execute` on the migration's connection.
  * Once per database. A hook alone, the model unchanged, makes a revision of its own.
  * Its checksum is the application's version of the code: the same id with another checksum blocks, so a changed hook
    gets a new id.
  * In a schema that is created, adopted or discarded it is recorded as skipped, since no rows of an earlier revision
    exist.
  * It is synchronous code, so it runs alike on the JVM, Node.js and in the browser's worker. It uses SQL, not a
    session: on SQLite a second connection would wait for the migration's write lock.
* **The live check** (`Drift`) compares the database with the last applied model before every migration. For an
  adoption or a manual migration it compares with the target.
  * Compared: tables, columns (type and nullability), primary, unique and foreign keys by columns and target, indexes
    by columns.
  * Not compared: names, defaults, checks (SQLite cannot report them).
  * PostgreSQL reads the schema module's `Catalog`, which now also builds for Scala.js; SQLite reads `table_info`,
    `foreign_key_list`, `index_list` and `index_info`.
  * A difference blocks; `checkLive = false` skips the check, and `DdlManager.drift()` lists the differences.
* **`ormMigrationPreview`** (the sbt plugin, beside `ormVerify`, on `ormVerifyUrl`) prints the plan for PostgreSQL or a
  SQLite file (`jdbc:sqlite:…`): status, changes with risks and approvals, statements, blockers. It changes nothing and
  knows nothing of the application's approvals, backfills or hooks, so it says "blocked as far as this task can see".
  In this build `SCALA_EE_ORM_VERIFY_URL` points `pocTests` at another database.

## Verification

`DdlPostgresSuite` (the laboratory) and `DdlSqliteSuite` (a file under `target/sqlite`) run the same 5 tests. Their
subject is `ddl_note` in four versions of its class, `NoteV1` to `NoteV4`.

* **The model:** its JSON round trip, SHA-256 of `abc`, and the plan from V1 to V2. That plan renames a column by
  stable id, widens a type, sets not null, adds a column, creates an index and drops a column.
* **Create and migrate:** creation and no change. The drop is refused without its approval, and the history stays at
  revision 1. With the approval the migration succeeds: on SQLite it rebuilds the table for `set not null`, the rows
  are kept, and a `Long.MaxValue` is stored and queried.
* **Blocked changes:** a required column for a table with rows, and a refused type. The cache case is discarded: an
  empty table at revision 3.
* **History and adoption:** a manual migration accepted by fingerprint, a tampered history detected, and adoption
  without a history. The live check found that this test's manual migration had forgotten to drop `level`; the test
  now drops it.
* **Backfills, hooks, the live check:**
  * Backfills:
    * V1 to V2 with a null `extra` is blocked, then migrates with a backfill (`concat('was ', body)` over the renamed
      column, a rebuild on SQLite).
    * V2 to V3 fills the required `level`.
  * Hooks:
    * A hook runs with the revision and the previous model, and sets one row.
    * Run again, it is not repeated; with a changed checksum it is blocked.
    * A hook alone makes revision 4.
    * A failing hook leaves no trace; in a new schema hooks are recorded as skipped.
  * The live check: a stray column is reported and blocks; `checkLive = false` passes.

Also: 99 tests in `pocTests` and the pilot's, `ormValidate` OK, `conformanceCheck` PASS (8 runs). The browser page
(`docs/browser/report.md`) adopts G2's schema with the live check in Chromium and Firefox. `ormMigrationPreview`
was run against the laboratory (blocked: tables without a history) and against a new SQLite file (`Created`, the
`create table … strict` statements).

## Not yet

* `ormMigrationPreview` with the application's options (they are code; a hook in the build could name them)
* type widenings beyond `integer` to `bigint` (the mapping has no length limits or numeric precisions)
