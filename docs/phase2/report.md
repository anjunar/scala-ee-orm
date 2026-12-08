# Phase 2 on the JVM: report

**8 December 2026 · architecture draft 0.9 · PostgreSQL 19.0, pgJDBC 42.7.13, JDK 25, Scala 3.9.0**

Phase 2 of the roadmap (`ARCHITECTURE.md` 15) is the query language, projections, bulk statements and keyset paging.
It is also the query half of AP0's gate G4, whose loading half AP0 met (`docs/ap0/report.md`). This report says what
was built, what the tests show, what was measured, and what is left.

## 1. What was built

| Item (7.3) | Where | Form |
|---|---|---|
| Whole aggregates | `Queries.scala` (`Query`), `core/QueryCompiler.scala` (`roots`) | `s.query[Order].where(o => …).orderBy(o => …).limit(n).list`, `one`, `option`, `count`, `exists` |
| Conditions | `api/Dsl.scala` | `===`, `=!=`, `<` … `>=` against values or other columns, `isIn`, `like`, `ilike`, `isEmpty`/`isDefined` on `Option` and `Ref`, `ref.is(entity)`, `&&`, `\|\|`, `!` |
| Navigation along references | `QueryCompiler.column` | `o.customer.get.get.name`: a left join per route, reused by every clause that walks the same route (7.2) |
| Owned collections | `Pred.Exists` | `exists(o.lines.each.quantity >= 3)`, any depth (`o.lines.each.discounts.each.percent`), through references (`o.lines.each.product.get.get.name`); a collection path outside `exists` is refused (7.2) |
| Owned to-one entities | `Holding.One` | `o.shipment.get.get.carrier`: a left join, like a reference |
| Explicit joins | `Query2`, `Query.join`, `Query.joinWhere` | `join(o => o.customer)` along a reference; `joinWhere[Order]((a, b) => …)` on any condition, a self-join included; lambdas then take both sources |
| Projections | `Projection`, `Projection2` | `select(o => tuple(o.status.col, count)).groupBy(o => o.status.col)`; `count`, `countDistinct`, `min`, `max`, `sum`, `avg`, `lower`, `upper`; tuples of two to four or a single column, decoded by the columns' codecs |
| Paging | `Query.page(size, after)` | Keyset on the query's order with the id as the last key; an opaque cursor; non-null keys required. `limit`/`offset` where a page number is asked for |
| PostgreSQL itself | `Fragment`, `sql"…"`, `raw`, `rawExpr`, `Session.rows` | A condition, a typed expression, or a statement of its own; arguments always bound, never spliced; `r` is the root's alias, `s1` a joined source's |
| Bulk change | `Update`, `Session.deleteWhere` | `s.update[Order].set(o => o.note := …).where(o => …).execute()` bumps the version of every changed root; `deleteWhere` cascades to owned rows and answers `StillReferenced` for a referenced root |

All of it rests on Property's capture protocol (7.1, Property 23): a query lambda's parameter is never an object, only
the root of paths; `PathCapture.rooted1`/`rooted2` turn the lambda into `Captured` values with scope, slot and
`PropertyPath`; `QueryCompiler` binds slot 0 to the root and slot 1 to a joined source and refuses a path of another
scope. Values are parameters (`$n::type`, typed by the column they meet); `isIn` binds one `jsonb` array.

### 1.1 Late rows (P2-F1)

A root's row carries its owned to-one entities as subqueries (4.2). PostgreSQL evaluates the select list before the
sort, so `order by … limit 3` over 1,333 matching orders ran 1,333 subqueries to keep 3 (E-O21, run 1). With a limit,
the compiler now finds, orders and cuts the roots in an inner select that carries the order keys as `__k0` …, and
builds the rows in the outer one:

```sql
select json_build_array(r."id", …, (select … from "shipment" r_0 where r_0."order_id" = r."id"))::text
from (select r.*, r."created_at" as __k0 from "orders" r where r."status" = $1::text
      order by r."created_at" desc limit 3) r
order by r.__k0 desc
```

A keyset page uses the same form; its cursor is built from the `__k` columns. A query with a joined source (`Query2`)
keeps the plain form (left for later, section 4).

## 2. What the tests show

`poc-tests/…/Phase2Suite.scala`, 11 tests against PostgreSQL 19.0 (41 with AP0's and phase 1's; `sbt --server
"pocTests/testFull"`):

1. `where` and `orderBy`: one statement; roots in the identity map (`get` answers without SQL); collections unloaded;
   `count`, `exists`, `option`; the late form with a limit and its order.
2. Navigation: two conditions and an order over `o.customer.get.get` share one left join; `@Embedded` columns by
   their prefix.
3. `Option`, the owned to-one entity, `isIn`, `like` on `Option[String]`, `&&`, `||`, `!`.
4. `exists` one and two levels deep, through a reference, and with two conditions on the same element.
5. Refusals: a collection path outside `exists`; an `exists` without a collection; `o.status === 5` and a wrong value
   type do not compile.
6. Projections: grouping by status, a single column through a reference, `countDistinct` through the owned to-one
   entity, `min`/`max`.
7. Joins: pairs of order and customer in one statement, one customer instance for all pairs, an inner join without a
   left join; a self-join (orders of the same customer created later: 6 pairs of 4 orders); a grouped projection over
   both sources.
8. `sql"…"`: an injection attempt is a bound value and matches nothing; a regular expression as a condition; a typed
   expression in a projection; `Session.rows` with a `uuid` argument; a value round-trips unchanged.
9. **G4**: building and compiling four queries (navigation and `exists`, a join, a self-join, a bulk update) constructs
   no entity (`Constructions.count` in the test model) and sends nothing, so no getter of an entity is called; a join
   along a non-reference, a wrong projection type and an unknown member do not compile.
10. Keyset paging: 25 orders in pages of 10 (3 pages), none twice, none left out, the same order as the whole list;
    a nullable order key is refused.
11. Bulk update bumps the version (a root loaded before saves stale); bulk delete cascades to the owned shipment;
    deleting a referenced customer is `StillReferenced`.

A value read from the entity parameter (`o.note === o.note.get`) is refused by `@compileTimeOnly` after type checking,
which munit's `compileErrors` cannot see; Property's `CaptureCompileSuite` (23.3) tests that rule by running the
compiler (P2-F2).

## 3. What was measured (E-O21)

`QueryBench.scala`: four shapes, E-O7's (a) and (b) among them, on `orm_bench` with 2,000 orders of 100 customers;
2,000 builds and 100 executions per round and shape, 30 rounds after a warm-up, medians. Pinned to the P-cores under
LOADRUN.lock; another session's build used 4 to 9 cores meanwhile.

| Shape | Build and compile | Execute, before P2-F1 | Execute, after |
|---|---|---|---|
| (a) filter, order, limit 3 | 1.1 µs | 3,904 µs | 450 µs |
| (b) join, group, tuple, limit 3 | 2.1 µs | 308 µs | 324 µs |
| (c) navigation and `exists` | 2.4 µs | 296 µs | 338 µs |
| (d) keyset page of 20 | 0.7 µs | 7,364 µs | 612 µs |

Building a query and compiling it to SQL costs one to three microseconds, against hundreds of microseconds for the
round trip: no statement cache for compiled queries is needed (7.1 point 3 allows one; it is not built). E-O7's
alias-instance prototype took 4.4 µs to build and render a two-alias query; the path-based DSL is cheaper and
constructs nothing. (b) and (c) did not change between the runs; the difference is the background load.

## 4. Findings

| Id | Finding | Done |
|---|---|---|
| P2-F1 | Owned to-one subqueries in a root's row ran for every matching root before `order by … limit` | Late rows (1.1) for `Query` and `page`; `Query2` keeps the plain form, open |
| P2-F2 | A `@compileTimeOnly` refusal is invisible to munit `compileErrors` | Covered by Property's compiler-running suite |
| P2-F3 | `Query2` joins two sources; `rooted3`/`rooted4` would allow four (7.1) | Two built; more by composition or `sql"…"` |
| P2-F4 | 7.3 lists `distinct on`, window functions, CTEs, `similarity`, array and `jsonb` operators as typed expressions | Not built as DSL; `rawExpr`/`raw`/`Session.rows` cover them |
| P2-F5 | Projections into a case class (7.3) | Tuples only; a case class needs Reflection's constructor, phase 4 with the mapper |
| P2-F6 | Tenant predicates on every source and a `sql"…"` that declares its sources (8.1) | Phase 5 |
| P2-F7 | `sql"…"` refers to the aliases `r` and `s1`: they are part of the contract now | Documented in `Dsl.scala`; 7.3 updated |
| P2-F8 | G4's "twenty most frequent application query shapes" (E-O8) need the application's queries | With the pilot (phase 5, Patrick's decision 9) |

G4's remaining cases: a missing `Ref` descriptor and an unmapped member fail mapping before SQL (phase 1's mapping
checks; an unknown member does not compile); a scalar fetch endpoint does not apply since fetch plans were withdrawn
(Q-O12); a correlated subquery is `exists`; tenant predicates are phase 5. G4 is met for queries on the JVM except
the application's shapes (P2-F8).

## 5. What is left

* Phase 3: the schema module, `ormValidate`, `ormVerify`, the sbt plugin.
* G3: the comparison with Hibernate 7.4 on loopback (Patrick's decision 7).
* P2-F1 for `Query2`; P2-F3 to P2-F6 as listed.
