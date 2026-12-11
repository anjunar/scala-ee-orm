# WP22: the query language covers the stack's SQL

Draft 0.71, 2026-12-11. Asked by the Anjunar stack's move (`ANJUNAR-STACK-PLAN.md`, section D.sql) on the owner's word
of 2026-12-10, after a code review: every DSL is to cover everything, "die SQL DSL [soll] heilig werden, also alles
komplett mit der DSL abgedeckt". The stack still sent 30 statements of its own (`sql"…"` through `Session.rows` and
`Session.execute`, `raw`, `rawExpr`, the catalogue). The inventory found eleven gaps, G1 to G11; this package closes the
ones the stack needs, in the query language (7.3), on PostgreSQL and SQLite.

## What is new

| Gap | Form | PostgreSQL | SQLite |
|---|---|---|---|
| G1 dates and times | `year`, `month`, `day`, `hour`, `minute`, `epochSeconds` of a `LocalDate`, `LocalDateTime` or `Instant` (and their `Option`s, evidence `Dated`); `secondsBetween(from, to)`; `greatest`, `least` | `extract(… from …)::int4`, an instant `at time zone 'UTC'`; `floor(extract(epoch …))::int8`; `greatest`, `least` | `strftime` on the stored ISO text; `max`/`min` over `coalesce`s, so that NULLs are left out as PostgreSQL's `greatest` does |
| G2 wide rows | `tuple` with 5 to 12 items | the projection decodes any width | same |
| G3 self-join | already there: `joinWhere[Same]((v, n) => n.number.col === v.number.col + 1)`; now tested with a grouped projection | | |
| G4 correlated subqueries | `existsIn[B](b => …)`, a `Pred` (`!` negates it), whose lambda names the query around it; `c.ref`, a root as a reference | `exists (select 1 from B j1 where …)` | same |
| G5 aggregate over no rows | `coalesce(e: Expr[V], fallback)` for a non-optional `e`: `coalesce(sum(x.col), BigDecimal(0))` | `coalesce` | same |
| G6 every language | `p.locales` (sorted), `p.translations` (a map), `p.inSomeLocale(v => …)` | `jsonb_object_keys`, the stored object, `jsonb_each_text` | `json_each`, `json_group_array`, `json(…)` |
| G7 elements in a projection | `each` in `select`, `groupBy`, `having` and `orderBy` of a projection: one row per element or link row; `where` keeps `exists` | inner joins | same |
| G8 `union all` | not built: the stack's moderation queue is two queries merged in memory | | |
| G9 similarity | `similarity(a, b)`, 0 to 1 | `pg_trgm`'s `similarity`; the database needs the extension | refused with a `MappingException` naming `pg_trgm` |
| G10 references to a root | `Database.referencesTo(target, model*)`: the `ForeignKey`s of the model's aggregates that name `target`'s table (table, column, root, cascade, tenant), from the mapping; `Session.isReferenced(key, id)` | `select 1 … limit 1` | same |
| G12 probes a server makes | `Database.ping()` (the dialect's `ping`, a failure thrown, the connection given back as broken) for a readiness check; `DdlManager.tables()`, the tables of the schema, for a start that refuses a schema another tool left | `select 1`; the catalogue | `select 1`; `sqlite_schema` |
| G11 literal text matches | `startsWith`, `istartsWith`, `endsWith`, `includesText`, `iincludesText` on a text path or expression: `%`, `_` and `\` match themselves | `like … escape '\'`, `ilike` | `like … escape '\'`, `lower` both sides |

### `existsIn`: how the subquery tells its paths from the outer query's

A query's lambdas are entry points of Property's capture protocol (7.1); a nested entry point has a scope of its own
(Property 23.3). Inside `where(c => … existsIn[Report](x => x.comment.col === c.ref))` the path at `x` belongs to the
inner lambda's scope, the one at `c` to the outer's. The compiler cannot tell which scope is the inner one from the
paths alone where the outer clause has no other path and the subquery is over the outer root's own class (a
self-correlation, `!existsIn[Visit](n => n.session.col === v.session.col && n.number.col > v.number.col)`): both scopes
then start at the same class, and guessing wrong turns "the next visit" into "the previous one" without an error. So
`existsIn` is an inline entry point of its own that captures a witness, the id path of its own parameter, in the same
evaluation as the condition (`Correlation.of`); `Pred.ExistsIn` carries that scope. The compiler maps it to the
subquery's alias, as it maps `as[V]`'s lambda to the variant (`Ctx.bases`), and compiles every other path in the
outer clause's scope. `Wp22Suite` checks the direction both ways round (outer path first and second).

`Query.ids` and `asRefs` stay uncorrelated (WP15); a column subquery (`x isIn (select col …)`) is an `existsIn` with
the comparison inside, so no `Query.values` was added.

### Semantics worth knowing

* An instant's parts are UTC's on both databases. `epochSeconds` cuts the fraction; `secondsBetween` is the difference
  of two `epochSeconds`, exact in integers on both databases (PostgreSQL's `extract(epoch …)` of a difference and
  SQLite's `julianday` would differ in the last second).
* Two `each` routes in one projection (`p.tags.each…` and `p.lines.each…`) join both: the rows are their product, as in
  SQL. The same route used twice is one join.
* `inSomeLocale` ranges over every language stored, configured or not; `locales` and `translations` read the stored
  object without the fallback chain (8.2). A localized member written as `None` in a language keeps no key for it.
* `isReferenced` in a session of a tenant reads a tenant-scoped table through the tenant's rows; without a tenant it
  reads every tenant's, as a check before a delete across sites needs. `referencesTo` lists ownership keys too
  (`cascade = true`); a caller that asks about its own aggregate's rows leaves those out.

## Not done

* G8 (`union all`): not needed; noted in the plan as optional.
* Truncation of dates (`date_trunc`) and the weekday: no site of the stack needs them.
* A typed result of `year(…)` and the others for an `Option` input stays `Expr[Int]`; NULL there decodes as 0 in a
  tuple. Group or filter on a present value.

## Evidence

* `Wp22Suite` (11 tests, PostgreSQL 19 on the laboratory and SQLite files under `target/sqlite`): correlated
  subqueries both ways, in a projection, a self-join, literal matches with `_` and `%`; date parts of three types,
  durations with an optional end, a month report with sums of `case` and `coalesce` (G5), ten columns; languages,
  translations, `inSomeLocale`, elements of a link table and of an owned list in projections, and `each` refused in
  `where`; similarity on PostgreSQL and its refusal on SQLite; `referencesTo` and `isReferenced`; `ping` and
  `DdlManager.tables` on both, and a ping that cannot reach a server throws.
* `docs/wp22/evidence/statements.txt`: the statements of six queries on both databases, written by the suite's last test.
* `sbt apiCheck`: the 1.0 modules stay compatible with 1.0 (new cases of `Expr` and `Pred`, new methods only).
