# E-O8 addendum: the stack's rows and where 1.1 answers them (A-O13, WP20)

2026-12-09. `docs/evidence/E-O8-existing-application.md` (3 December 2026) stays as it was written. This addendum adds
what the stack audit of 8 December (`ANJUNAR-STACK-AUDIT.md`, sections 3, 4 and 6.9) counted and E-O8 did not record,
and names for each row the work package of `ORM-1.1-PLAN.md` that answers it and its state on `master` (draft 0.58).

## Counts that differ from E-O8

E-O8 searched the sources with other patterns; the audit's counts are the newer ones.

| What | E-O8 | Audit |
|---|---|---|
| Entities | about 197 | 209 (6 hierarchies) |
| JPQL strings | 413 | 418 in 139 files |
| Bulk statements | 44 | 42 |
| Named entity graphs, `@EntityGraph` uses | 38, about 230 | 38, 230 |
| `@Localized` classes, `@Translation` fields | not counted | 66, 153 |
| Unique constraints | not counted | 43 |
| Lifecycle callbacks | not counted | 16 |
| Pessimistic locks on finders and queries | not counted | 60 uses |
| Converters, JSON columns, transient members | not counted | 3, 1 type, 54 |
| `REQUIRES_NEW` methods, `afterCompletion` hooks, time-outs | not counted | 11, 5, 13 workers |

## The stack's rows

| The application uses | Package | State |
|---|---|---|
| Many-to-many (6, 4 join tables), ordered | WP11, WP11b | done: `SetProperty[Ref[T]]` and `ListProperty[Ref[T]]` as link tables (`@JoinTable`, `@OrderColumn`) |
| `LocalDateTime`, `LocalTime`, `java.math.BigDecimal`, byte arrays, `@Lob` | WP12, WP12b | done: codecs; `Deferred[T]` for large columns loaded on access |
| Converters, a JSON column type, transient members | WP12 | done: `ColumnConverter` with `@Convert`, `@JsonColumn`, `@Transient` |
| Unique constraints, composite indexes, lengths, precision | WP13 | done: `@Unique` (led by the tenant), `@UniqueAcrossTenants`, `@Index`, `@Column(length, precision, scale)` |
| Lifecycle callbacks | WP14 | done: `BeforeSave`, `BeforeDelete`, `AfterLoad` |
| Locks on finders and queries, `skip locked`, force increment | WP15 | done: `forUpdate`, `skipLocked`, `noWait`, `lockTimeout`, `forShare`, `get` with a `LockWait`, `Session.forceIncrement` |
| `REQUIRES_NEW`, time-outs, isolation, hooks, a read-only request mode (F-AS15) | WP10 | done: `transactionWith`, hooks, `UnitOfWork` modes, CDI's `@RequiresNew`, the REST unit of work (`rs`) |
| A bounded pool (Agroal) | WP17 | done: `JdbcSource.over` and `JdbcSource.pool` over a `DataSource` |
| Back-pointers (`mappedBy`) | WP6 | done: `@Owner`, moves within an aggregate |
| References set from documents | WP7 | done: the mapper's reference SPI, `OrmJson.configure` |
| i18n: other locales, an index per locale, the fallback chain (F-AS6) | WP2, A-O12 | done: D-I3 chain, `translations`, `@Localized(indexed = true)`, `I18nMigration` |
| The existing Hibernate schema and its data | WP18 | open: on the lab's `stack_hibernate` schema only; a rehearsal with real data needs the owner's yes |
| Queries: `having`, `case`, `cast`, `coalesce`, `size`, subqueries | WP1, WP15 | done; `union` and CTEs stay `sql"…"` (D-S5) |
| Dynamic search: a path from a property name | WP15 | done: `Paths.named` |
| Bulk update and delete with expressions, native DML | WP15 | done: `:=` with expressions, `Session.execute` |
| Owned entities in queries and bulk writes (F-UP12) | WP15 | done: `Session.elements` |
| `@Generated` on owned entities and variants, a variant's own collections | WP3 | done |
| A lazy load after another writer's save, on a GET | WP16 | done: a read-only session takes the current rows (D-S4) |
| `@Required`, `@OrderBy`, `ValidationFailed`, the development mode, `@References` | WP19 | done; `Fetch` withdrawn (Q-O2) |
| Unique violations as a field error | WP8 | done: `UniqueKeys` with Validation 1.1's `PropertyPath` |
| A client's stale version | WP21 | done: `OrmJson.checkVersion`, 409/428 |
| Named entity graphs as fetch and JSON shape | none in the ORM | collections and references load on access in `@BatchSize` chunks (Q-O2, Q-O7); the JSON shape is the mapper's `View` |
| Second-level cache | none | deferred without a version (Q-O11) |
| PostgreSQL 18.6 in production | none | 19 stays required (`error_on_null`) |
| H2 in tests | none | PostgreSQL 19, or SQLite (14.4) |