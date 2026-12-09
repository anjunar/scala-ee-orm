# WP3: mapping limits of 1.0 (P1-F4, phase 5's limits)

Done 2026-12-09, draft 0.58. The plan's items (`ORM-1.1-PLAN.md`, WP3) and where each landed:

| Item | Built |
|---|---|
| `@Generated` on owned entities (P1-F4) | Allowed on any entity of an aggregate. The write answers the values itself: on PostgreSQL each element insert CTE returns `id` and its generated columns, and the statement's answer is one `[id, version, generated…]` per root followed by one `[id, generated…]` per inserted element of a class with generated members, still one statement; on SQLite such an element's insert step answers `json_array(id, generated…)` (`WriteCheck.Answered`, counted as `Count`). The session sets the values on the instances and takes their snapshots again, so a second save writes nothing |
| `@Generated` on a variant (3.5) | Allowed: its column is one of the base table's (nullable as every variant's own column), returned for every root and set only on the instances of the variant that owns it |
| owned collections of a variant (3.5) | Lists and sets a variant declares itself are part of the aggregate's tree (`EntityMapping.tree` takes the base's and every variant's own collections), written, loaded on access, queried through `as[V]` and deleted by the cascade as the base's; their rows name the owner's row in the base's table. An owned to-one entity of a variant stays refused: its row would be part of every row's JSON of the base |
| statement counts | Unchanged: the generated values come back in the write's own answer. G2's model has no owned generated member, so `conformance` keeps its lines |
| `ormValidate` codes | None changed: the two refusals were model errors thrown by the mapping (no code of their own); the remaining refusal (a variant's owned to-one entity) is one too |

Tests: `Wp3Suite` (PostgreSQL and SQLite) over `W3Model.scala`: an owned set with a generated instant (insert,
update with a new element, reload compares the stored values, statement counts), a root hierarchy whose variant
`W3Faq` has its own generated member and owned list and `W3Text` its own owned set (`saveAll` of both, load on access,
a query through `as[W3Faq]`, list edits, delete by cascade).

The hydration of a variant's row now walks the variant's collections (its base's and its own); the eager ones keep the
base's order in the row.