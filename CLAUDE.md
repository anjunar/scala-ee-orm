# Scala EE ORM — instructions for agents

## What this project is

The ORM of the Scala EE family: aggregates of property-based Scala 3 classes (Scala EE Property, Reflection) on
PostgreSQL 19, one atomic SQL statement and one round trip per ordinary operation, on the JVM, in a native image and on
Node.js (WebAssembly with JSPI).

State (2026-12-08): architecture draft 0.43 (`docs/ARCHITECTURE.md`) with the owner's decisions of 2026-12-08: Q-O1,
Q-O3 to Q-O6 and Q-O8 to Q-O11 as recommended, Q-O5 as WebAssembly with JSPI (one direct-style `Session`, no
`AsyncSession`; XR-O1 to the JSON mapper, approved); Q-O7 and Q-O12: collections and references load on access, in
chunks set by `@BatchSize` like Hibernate's, fetch plans withdrawn (Q-O2; XR-O2 to Property, XR-O3 to the mapper,
approved). Q-O13 (LoadInBatch everywhere) and Q-O14 (@BatchSize counts owners, default 1, Ref.get lazy) as recommended. AP0's first part is done (`docs/ap0/report.md`): G1 met on PostgreSQL 19.0 (`error_on_null` raises
22004), the Order slice in `api`, `core`, `jdbc` and `poc-tests` on the JVM, with an ORM-side stand-in for XR-O2, replaced in draft 0.10 by Property 7.9
(`unload(loader)`, `fill`, `isLoaded`, `Property.inPropagation`): every read or write of an owned collection loads it. Phase 1 on the JVM is done (`docs/phase1/report.md`, draft 0.8): aggregates of any fixed depth (owned lists, sets, to-one
entities), value arrays, `jsonb`, `@Embedded`, `saveAll`, `refresh`, `retrying`, read-only sessions, the `Validator` SPI,
`force_generic_plan` on the ORM's connections (E-O19). Phase 2 on the JVM is done (`docs/phase2/report.md`, draft 0.9): the query language
(`Query`, `Query2` joins, projections, keyset `page`, `sql"…"`, `Session.rows`, bulk `update` and `deleteWhere`), G4 met
for queries; the owner's twelve decisions of 2026-12-08 are in section 14.2 (pilot as a copy under `pilot/`, npm `pg`
local only, no local 1.0.0, G3 against Hibernate 7.4 from the Coursier cache). 65 tests in `pocTests`
(`sbt --server "pocTests/testFull"`; sbt 2 replays passed tests otherwise). Phase 3 on the JVM is done (`docs/phase3/report.md`, draft 0.11): the schema module (`schema`), `ormValidate`/`ormVerify`
(`validator`) and the sbt plugin `sbt-scala-ee-orm` (compiled into the metabuild too; `pocTests/ormValidate`). G3 is met on the JVM over loopback
(`docs/g3/report.md`; network hop and a quiet repeat open). Phase 4 is done (`docs/phase4/report.md`, draft 0.13): `node`
(node-postgres, WebAssembly with JSPI), G2 for the runtimes (`sbt conformanceCheck`; `SCALA_EE_ORM_NATIVE=0` skips the
native image), `saveChanges`, save observers, and the modules `validation`, `cdi`, `json-mapper`, `servlet`. Phase 5 is done (`docs/phase5/report.md`, draft 0.14): tenants (`@TenantScoped`, `db.sessionIn(SessionScope(…))`),
`@Localized` text (jsonb by locale), single-table inheritance (`@Discriminator`), and the pilot `pilot/gallery` (a copy of
the application's gallery, `sbt --server "pilotGallery/testFull"`, database `orm_pilot`; the application stays untouched).
The phases of 1.0 are done. Property Policy PP4 is done here (`docs/pp4/report.md`, draft 0.15): the module `policy` (`scala-ee-orm-policy`), its kit in `PolicySuite`, A-PP3 in `PolicyCdiSuite` (69 tests in `pocTests`).
XR-O4 (the mapper's reference SPI) is decided: after 1.0, in the mapper's 1.1 (draft 0.16, 14.2 point 13); the ORM writes `Ref`s as ids and reads none.
G3-F3 (allocation) is reduced (`docs/perf-alloc/report.md`, draft 0.17): snapshots keep values (`Columns`), `RowReader` reads the rows, `Timestamps` reads `timestamptz`; 1.2 instead of 1.9 MiB per page, median about 10 % shorter. The owner accepts the remaining memory where it costs no performance: no invasive change only for bytes. 72 tests in `pocTests`.
Q-O15 is decided for 1.1 (draft 0.18, 14.3): `@Owner` in an owned entity, set on add and remove through a hook in Property 1.1 (XR-O5), never merged by the mapper (XR-O6); 1.0 keeps rule 3 (no inverse members), nothing of it is built.
Q-O16 (SQLite beside PostgreSQL) is decided (b) (draft 0.20, 14.4): the seam is built, `spi.Dialect` and `Database(..., dialect = Dialect.postgresql)`; every text a session sends and every failure goes through the dialect (`DialectSuite`); SQLite itself is a module of 1.1. Keep new SQL behind the dialect.
Q-O17 (the browser, draft 0.21, 14.5): points 1 to 5 and 7 decided as recommended (Web Worker on sqlite-wasm, OPFS `opfs-sahpool`, one tab, JavaScript first, no sync); point 6 (schema changes) open, a tool like `hibernate-ddl-manager`. Order: SQLite on the JVM, Node.js, then the browser. SQLite on the JVM is built (draft 0.22, `docs/sqlite/report.md`): modules `sqlite` (dialect, JVM and JS) and `sqlite-jdbc`; a save is checked steps (`insertSteps`/`updateSteps`), queries share `SqlQueryCompiler`; `SqliteSuite` (13 tests, a file under `target/sqlite`, no server). Node.js over `node:sqlite` (`sqlite-node`, plain JS, draft 0.23); `conformanceCheck` has SQLite runs (JVM, native image, Node.js) against `conformance/golden-sqlite.txt`. The ORM DDL manager's core is built (draft 0.24, `docs/ddl/report.md`): module `ddl` (JVM+JS, history `orm_schema_history`, planner, PG backend), `Sqlite.ddl` (rebuilds); `DdlPostgresSuite`/`DdlSqliteSuite` over `NoteV1..V4`. Its remaining items are built (draft 0.26): backfills (`Backfill`, `Fill`), hooks per revision (`Hook`, the owner's yes; id and checksum in the history's `steps`, inside the migration transaction), the live check (`Drift`, `checkLive`; PG reads `schema.Catalog`, now JVM+JS; SQLite its pragmas) and `ormMigrationPreview` (`SCALA_EE_ORM_VERIFY_URL` for another database). The browser module is built (draft 0.25, `docs/browser/report.md`): `sqlite-browser` (`BrowserSqlite.open`, Web Lock per OPFS directory, `opfs-sahpool`), checked by `conformance-browser` (Node row `node-wasm-sqlite` in `conformanceCheck`; the page `conformance-browser/web/index.html` after `conformanceBrowserBundle`, served by `conformance-browser/web/serve.mjs`; Chromium and Firefox PASS, WebKit on Windows only in memory). `js.Promise#then` is fine in a described module since the family moved to Reflection 1.0.1 (2026-12-08; F-B1, 510ca35; `BrowserMain` uses it); on Reflection 1.0.0 the plugin could not read it. npm `@sqlite.org/sqlite-wasm` into this `node_modules` only; `sqlite-jdbc` into the Coursier cache. 1.1 is planned and decided (draft 0.28, 14.7: D1 to D7, D-I1 to D-I5; D-I3 "the exact locale, then `en`, then the language present"); `1.0.x` (from eb9b2fa) is the 1.0 release branch, `master` is 1.1. master is `1.1.0-SNAPSHOT`; `sbt apiCheck` (MiMa and TASTy-MiMa, `project/ApiCheck.scala`, `api-check/`) holds the modules of 1.0 to 1.0, by default the `1.0.x` branch's publishLocal (`SCALA_EE_API_BASELINE` for another). The stack's packages WP10 to WP20 (A-O1 to A-O13) are in `ORM-1.1-PLAN.md` with decisions D-S1 to D-S6 and Q-UOW1 to Q-UOW4 taken as recommended (the owner's delegation, 2026-12-08); the transactions' design is `docs/uow/design.md`. WP1 (queries) is done, `docs/wp1/report.md`. WP10's core (transaction options, `transactionWith`, hooks, time-out, `SessionScopes`, `UnitOfWork`, the unit `OrmFilter`) is done; its CDI step (`TransactionServices`, `@RequiresNew` and the other options) is done on CDI 1.1.0-SNAPSHOT; the REST unit of work, module `rs` (`scala-ee-orm-rs`, `OrmUnitOfWork` on JAX-RS 1.1.0-SNAPSHOT), is done, `docs/orm-rs/report.md`; CDI 6.1 (`CurrentSession` answers the request's unit, `Database.onUnitOfWork`) is done, so WP10 is complete. WP7 (JSON references and `@Owner` on the mapper's 1.1, `docs/wp7/report.md`) is done. WP8 (Validation 1.1's `PropertyPath`, `UniqueKeys`, `docs/wp8/report.md`) is done. WP17 (`JdbcSource.over` and `JdbcSource.pool` over a `javax.sql.DataSource`, Agroal in `Wp17Suite`, `docs/wp17/report.md`) is done. WP21 (a client's stale version: `OrmJson.prepare`/`checkVersion`, `VersionRequired`, 409/428 in orm-rs, `docs/wp21/report.md`) is done; change a loaded root from a document through `OrmJson.prepare`, or directly through a mapper built by `OrmJson.configure` (it registers the mapper's version hook, draft 0.41). A-O14 (module `rs-json`: `OrmEntityLoader`, `OrmVersionCheck`, `StaleProblemsMapper` for JAX-RS's JSON module; `Session.loadedValue`, `Session.pendingChanges`; `docs/ao14/report.md`) is done; a rule that decides whether a change is allowed is a `ChangeCheck`; without CDI the loader is `OrmEntityLoader.onThread(db)` over `UnitOfWork.current`. WP2 (i18n, `docs/wp2/report.md`) is done: the chain D-I3 (exact locale, `en`, fallback, the database's locales, key order), text types D-I4 (ORM008), the editor `session.translations(entity)`, terms `in`, `exact`, `defined`, `missing`, an index per locale (`@Localized(indexed = true)`), `LocaleResolver` (`SessionScopes.of`, `OrmRest.acceptLanguage`, a CDI bean), and the move from `hibernate-i18n` as a DDL hook (`I18nMigration.fromHibernateI18n`, D-I5); `conformance` has a localized member. JAX-RS 1.1 maps the mapper's `stale` to 409 itself; `StaleProblemsMapper` is optional.
 A client of the ORM's server builds its mapper with `OrmJson.configureClient` (no version hook). WP6 (`@Owner`, moves within an aggregate, `docs/wp6/report.md`) is done, `docs/wp10/report.md`. The second pilot is `pilot/user` (A-O7, `sbt --server "pilotUser/testFull"`, database `orm_pilot_user`, findings F-UP1 to F-UP17 in `pilot/README.md`).


**Never run `sbt clean` here**: the laboratory cluster lives in `target/pg19lab`. It also holds `stack_hibernate`, the stack's real Hibernate schema without data (WP18, A-O6; schema dump in `_stack/lab`, rebuilt only by the stack's own `LaboratorySchema`; `_stack` belongs to another session). A rehearsal with real data needs the owner's yes.

The laboratory: a throwaway cluster from PostgreSQL 19's binaries in `target/pg19lab` on 127.0.0.1:54329 (trust; the
service `postgresql-x64-19` on 5432 and PostgreSQL 18 stay untouched). Start it with
`pg_ctl -D target/pg19lab -l target/pg19lab.log -o "-p 54329 -c listen_addresses=127.0.0.1 -c shared_buffers=256MB" -w start`
before `sbt --server "pocTests/test"`. Load runs (benchmarks) only under `C:\Users\Patrick\IdeaProjects\LOADRUN.lock`,
announced, pinned to the P-cores (0xFFFF). Install nothing, except npm `pg` into this project's `node_modules` (14.2,
decision 8).

Everything starts from `docs/ARCHITECTURE.md`; cite its sections and ids (Q-On, A-On, R-On, E-On, XR-On).

## Rules

* Run sbt only from PowerShell (`sbt --server "a; b"`), never through Git Bash's `powershell.exe`.
* Siblings come from `~/.ivy2/local` (master: every sibling at 1.1.0-SNAPSHOT, Reflection 1.0.1 released; the 1.0.x branch keeps its 1.0 pins). Never change their repositories.
* No `lazy val` in library code; no run-time reflection (Reflection's registry only).
* Documents and code in English; the owner writes German, answer him in German.
* Local commits only; never push, tag, add a remote or publish without the owner. Nothing goes to Maven Central before
  the family's joint release; the owner signs and uploads.
* `docs/evidence/` holds the experiments of drafts 0.2 and 0.3 unchanged; new evidence goes under the phase's folder
  (`docs/ap0/evidence/`).
