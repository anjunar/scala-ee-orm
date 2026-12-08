# WP1 of 1.1: queries (D3, D4, P2-F1; draft 0.30)

The plan's first package (`ORM-1.1-PLAN.md`, WP1). It was paused at ea9adb7 for the stack's work (the unit of work's
design, the second pilot), and resumed on 2026-12-08.

## What it adds

| Item | API | PostgreSQL | SQLite |
|---|---|---|---|
| Window functions (D3) | `rowNumber`, `rank`, `denseRank`, `lag(e, n)`, `lead(e, n)`, then `.partitionBy(…)` and `.orderBy(…)`, in a projection | `f(…) over (partition by … order by …)` | the same text (SQLite 3.25 and later) |
| `distinct on` (D3) | `query.distinctOn(o => o.customer.col)`: of each group the first root in the query's order, the result ordered by the expression, then that order; `count` counts the groups; `page` refuses | `distinct on (…)` | `row_number() over (partition by … order by …)`, the first row of each group |
| `sql"…"` with tenants (D4) | `s.rows(sql"…".from[Note].from[Writer])` | each declared aggregate's tables (the root's and every owned one) shadowed by a `with` of the same name holding the tenant's rows | the same, the table behind the `with` named `main."t"` (`Dialect.tableBehindCte`) |
| Refusal (D4) | in a tenant's session, a `sql"…"` that names a tenant-scoped table, root or owned, which it does not declare | `IllegalArgumentException` before any SQL | the same |
| Late rows for joins (P2-F1) | `Query2` with `limit`/`offset` | the inner select cuts the ids (`__r`, `__s1`) and the order's keys, the outer joins the rows | the same |

## Faults found and fixed on the way

* **F-UP11** (the user pilot, `pilot/README.md`): D4 shadowed the root's table only, so an owned table was read across
  tenants and an undeclared fragment naming it was not refused. `Database.aggregateTables` gives every table of an
  aggregate to both.
* **F-W1:** `Query2` built its row with PostgreSQL's `json_build_array`, so no joined query ran on SQLite (it had no
  test there). `QueryCompiler.pairRow` is the dialect's.
* **F-W2:** on SQLite, a `with "note" as (select … from "note" …)` is a circular reference. The body names the table
  with its schema (`main."note"`).

## Verification

| Run | Result |
|---|---|
| `Wp1PostgresSuite`, `Wp1SqliteSuite` (one abstract suite, the same four cases on both databases) | 8 passed |
| G2 (`conformanceCheck`): the line `query: window …` in `golden.txt` and `golden-sqlite.txt` | PASS, 7 runs (JVM, native image, Node.js on WebAssembly, SQLite on the JVM, in a native image, on `node:sqlite`, sqlite-wasm), 20 lines each |
| `pocTests/testFull`, `pilotUser/testFull`, `pilotGallery/testFull`, `apiCheck` against 1.0 | 104, 6 and 3 passed; `apiCheck` PASS |

The new texts reach the database through `Dialect.compiler` (windows, `distinct on`, the pair row) and
`Dialect.tableBehindCte`, so `DialectSuite`'s rule, every text through the dialect, holds for them.

## Not in WP1

* `union`, CTEs as a typed form: `sql"…"` (D3, D-S5).
* Keyset paging of a `distinctOn` query: refused, the order starts with the distinct expressions.

## A limit of the refusal

The check reads identifiers, not the statement's structure: a column or alias spelt like a tenant-scoped table (an
`orders.note` column beside a table `note`) counts as naming it. Declaring the type (`.from[Note]`) answers it; the
check errs on the side of refusing.
