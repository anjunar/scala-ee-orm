# Changelog

## 2.1.0 (not released)

* Spaces: a second level below the tenant, for an application whose members each have something of their own on one site. A
  root that is `@SpaceScoped` beside `@TenantScoped` gets a `space uuid` column in every table of its aggregate, and a session
  with `SessionScope(tenant = Some("berlin"), space = Some(area))` reads and writes that space only: loads, collections,
  links, queries, bulk statements and declared `sql"…"`. The foreign keys carry the space, so the database refuses a row that
  names one of another space. `@Unique` is a space's, `@UniqueAcrossSpaces` its tenant's (`docs/ARCHITECTURE.md` 8.1.1,
  `docs/spaces/report.md`).
* `SessionScope.everySpace(tenant)` reads across the spaces of one tenant and writes nothing. `p.space` is a root's space in a
  query, `Session.spaceOf(root)` that of a loaded one.
* `Session.deleteSpace(space)` deletes a whole space whatever features an application has, also where its roots refer to each
  other. `Database.spaceRoots`, `Session.queryOf(descriptor)` and `Session.deleteMatching(descriptor, condition)`, to export
  one or to delete parts of it.
* `SpaceMigration.backfills` puts the rows of existing tables in a space when their classes become `@SpaceScoped`.
  `@SpaceScoped("00000000-0000-0000-0000-000000000000")` gives the column a default instead: no backfill is needed, and the
  application's version before goes on writing rows to those tables.
* `DataChange.space`: a live query sleeps through the changes of other spaces, also through `ChangeRelay`. Servers of 2.0 and
  2.1 understand each other's messages.
* Fixed: a live query of a tenant was not run again when a root without a tenant was deleted in another tenant's session and
  took rows of this one's along (`OnDelete.Cascade`).
* `Session.statementCount` counts the statements that were sent, no longer one that was refused for a missing tenant or
  locale.

## 2.0.0 (2026-12-28)

- Map immutable case-class aggregates through TableSource and EntityShape; use typed queries, snapshot-based writes, references, owned collections, version guards, tenant and locale mappings, deferred fields, hierarchy variants and SQL CHECK constraints.

* Live queries: `db.live { show(Session.current.query[Task].list) }` runs its body now and again after each commit that
  changed something of what it read, whoever committed it: `save`, bulk statements, `execute`, a cascade. An aggregate
  read by its id counts by itself, a query by its tables, and another tenant's changes not at all. On the JVM, in a native
  image and on Node.js, with PostgreSQL and SQLite (`docs/ARCHITECTURE.md` 8.5, `docs/live/report.md`).
* `ChangeRelay(db, source)` tells the live queries of an application's other servers on the same PostgreSQL database, with
  `LISTEN` and `NOTIFY`. `Database.onChange` and `Database.changed` are the two ends for anything else.
* `ormValidate` runs before a module's tests, `run` and `package` without a setting, so that a mapping that cannot work
  stops the build and not the application's start. `ormValidateOn := Set.empty` switches it off. A build that enables
  the plug-in and has findings fails now where it passed with 1.1 (`docs/orm-validate/report.md`).
* `ormValidateOn` takes `run` too, and `test` stands for `testFull`, `testOnly` and `testQuick` as well; in 1.1 only
  sbt's `test` was meant, and `testFull` passed over a broken mapping.
* The result of `ormValidate` is cached on the content of the class path: a second run over the same classes starts no
  JVM.
* `ormValidate` on a Scala.js module, which ended with "No ReflectionProvider found".
* A finding of the schema (ORM005) names the class of the wrong key or column and its source position, not every root;
  the position of a mapping error is its member's.
* PostgreSQL 15, 16, 17 and 18 beside 19. 1.1.0 needs 19, for the function `error_on_null` in every save; the statement
  now uses `jsonb_set_lax`, with the same meaning and the same SQLSTATE. An older server is refused at the first
  connection: "Scala EE ORM needs PostgreSQL 15 or later; this server is PostgreSQL 14" (`docs/pg15/report.md`).
* A transaction's `timeout` on PostgreSQL 15 and 16, which have no `transaction_timeout`: the server ends a statement or
  a pause that takes longer than the whole transaction may.
* Fixed on Node.js: a connection that the database ended, as at its restart, ended the server's process with an
  unhandled `error` event. The pool now opens a new connection; a statement on a connection that was in use fails with
  `SqlFailure` (08006).
* Fixed: in a read-only session the translation editor took the fallback in a member for a value of the session's own
  locale; `get` and `locales` now answer the stored languages only.
* Fixed: `translations.set` in the session's own locale stored nothing where the value equalled the fallback the member
  was loaded with; the language now has it after the save.
* Fixed: SQLite's first connection in a second class loader of one JVM, as with two modules' suites in one sbt or two
  applications in one server, failed with "No suitable driver found for jdbc:sqlite:…". `SqliteJdbcSource` no longer
  asks `DriverManager` for a SQLite URL (`docs/sqlite/report.md`).

## 1.1.0 (2026-12-13)

The first release on Maven Central; 1.0, below, was never published on its own. The design is `docs/ARCHITECTURE.md`
(14.8 lists what 1.1 contains); each work package has its report under `docs/`.

### Databases and platforms

* SQLite beside PostgreSQL: `scala-ee-orm-sqlite` (the dialect), `-sqlite-jdbc` (JVM), `-sqlite-node` (`node:sqlite`),
  `-sqlite-browser` (a worker over sqlite-wasm and OPFS, one tab per directory).
* The DDL manager `scala-ee-orm-ddl`: a history of revisions, a planner, backfills, hooks per revision, the live check,
  `ormMigrationPreview`; the move from a Hibernate schema (`adoptLive`, `HibernateMove`, `I18nMigration`).
* `JdbcSource.over` and `JdbcSource.pool` over any `javax.sql.DataSource`.
* On Node.js linked to WebAssembly, a wait for the database is one of Servlet's suspensions (`spi.Waits`), so CDI's
  request context survives it.

### Mapping

* Many-to-many: `SetProperty[Ref[T]]` and `ListProperty[Ref[T]]` on link tables (`@JoinTable`, `@OrderColumn`).
* `@Owner` back-pointers, moves within an aggregate, `@ListIndex`.
* Codecs: `LocalDateTime`, `LocalTime`, `java.math.BigDecimal`, `Array[Byte]`, JSON; `ColumnConverter` with `@Convert`;
  `Deferred[T]` for large columns read on access; `@Transient`.
* `@Generated` on owned entities and variants; a variant's own collections.
* Keys and columns: `@Unique` led by the tenant, `@UniqueAcrossTenants`, `@Index`, `@Column(name, length, precision,
  scale)`, `@Required`, `@OrderBy`, `@References`, `@SchemaIds`.
* `@Localized` text with the locale chain, the translation editor, per-locale indexes and `LocaleResolver`. The
  editor shows what any save of the aggregate wrote, also a new entity's first save in the session's language (F-C4-9).
* A foreign key gets no derived index where a unique key, the primary key or a composite `@Index` of its table already
  leads with its columns in the same order, the tenant included (F-C4-10). On an existing database the DDL manager's
  next revision drops the index an earlier version derived (a locking change, no approval); the schema module calls
  that drop safe, so `apply-safe` takes it and `validate` reports it until then.
* Lifecycle callbacks `BeforeSave`, `BeforeDelete`, `AfterLoad`.

### Sessions, transactions, queries

* `session.insert(root)` writes a new aggregate and keeps nothing of it; `session.detach(root, discard)` and
  `session.clear(discard)` let go of what a session holds and refuse unsaved changes unless `discard`. A detached
  instance is refused by `save` and `delete`; load it again. For bulk writes in one transaction (F-C4-11,
  `docs/fc411/report.md`).
* `rows(sql"…".from[T])` in a tenant's session writes the tenant's filtering CTEs `as not materialized` (PostgreSQL
  and SQLite), so a fragment that names a table twice (a self-join, a correlated `not exists`) reads the table's
  indexes instead of a materialized copy of the tenant's rows (F-C4-12a, `docs/wp1/report.md`).
* `includesAnyId(ids)` and `includesAllIds(ids)` on a `SetProperty[Ref[T]]` or `ListProperty[Ref[T]]` in a link table:
  any of several ids in one condition (the ids one parameter), all of them in one condition per id; no ids is false
  for any, true for all (F-C4-13, `docs/wp11/report.md`).
* `StaleProblemsMapper` (module `rs-json`) has an `@Inject` constructor without parameters: JAX-RS's CDI module makes
  every `@Provider` a bean, and CDI took its primary constructor, whose two strings no bean has (C201 twice). Every
  class the ORM ships that becomes a bean (the three mappers, `TransactionalInterceptor`) is checked by the CDI
  validator (F-C4-12, `docs/ao14/report.md`).

* Transaction options (read-only, time-out, isolation, `RequiresNew`), hooks, `SessionScopes`, `UnitOfWork`.
* Integrations: the servlet unit filter, CDI's `CurrentSession` and `@Transactional`, the JAX-RS unit of work
  (`scala-ee-orm-rs`), JSON versions and stale problems (`scala-ee-orm-rs-json`).
* Locks (`forUpdate`, `skipLocked`, `noWait`, `lockTimeout`, `forShare`), and the query language's additions: string
  functions, `coalesce`, `cast`, `when`, `isA`/`as`, `having`, subqueries, bulk updates with expressions, elements with
  their roots.
* The query language covers what an application wrote as SQL (WP22): correlated subqueries `existsIn[B](b => …)` and
  `root.ref`; `year`, `month`, `day`, `hour`, `minute`, `epochSeconds`, `secondsBetween`, `greatest`, `least`;
  `tuple` up to twelve items; `coalesce` of a non-optional expression; a localized member's `locales`,
  `translations` and `inSomeLocale`; `each` in a projection's expressions; `similarity` (PostgreSQL's `pg_trgm`);
  `startsWith`, `endsWith`, `includesText` taken literally; `Database.referencesTo` and `Session.isReferenced`;
  `Database.ping` and `DdlManager.tables`, so that a server's readiness and start checks send no SQL text of their own.
* Conditions, orders and paths from selectors outside a query (WP23): `Pred.of[T](t => …)`, `Sort.of`, `Sort.all`,
  `Paths.of[T](_.member)` (typed by the member) and `Paths.at(path)`, so that code which builds a query's parts
  beforehand, a search provider, names no member by a string. The translation editor takes selectors too:
  `session.translations(post).get(_.title, "en")`, typed by the member (`Translations[E]`).
* A read-only session's lazy load takes the current rows; a writing one reports `StaleAggregate`.
* A client's stale version: `OrmJson.checkVersion`, 409 and 428.
* Validation: `PropertyPath` of the violations, unique keys as violations, an empty `Ref` read as absent.

### From the family's security review of 2026-12-12

* `page(size, after)`: a cursor that no page of the query gave is an `IllegalArgumentException`, which a web
  application answers with 400; it was a `ClassCastException`, a syntax error of the JSON parser or the database's
  error, so a 500.
* A locale a query names (`in("de")`) is letters, digits, `-` and `_`, else an `IllegalArgumentException`: it stands in
  the statement as a literal and may come from a request.

### Tooling

* Findings of `ormValidate` with source positions; `ormMigrationSettings`; the sbt plug-in tested by `scripted`.
* `db.developmentMode` reports roots a session changed and never saved.

## 1.0.0 (not released; part of 1.1.0)

The first version, on the branch `1.0.x`: PostgreSQL 19, the JVM, native images and Node.js.