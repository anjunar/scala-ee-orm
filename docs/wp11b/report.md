# WP11b: ordered lists of references, `ListProperty[Ref[T]]` in link tables

Draft 0.46, 2026-12-08. The package is in `ORM-1.1-PLAN.md` (WP11b; WP11's F-W11-2, asked by the coordinator for the
stack's `Support#RequirementRelated (draft_id, related_id, position)`). The owner was away ("Kläre so viel wie möglich
selbst"); the decisions below are mine.

## The mapping

```scala
@Table("Support#RequirementDraft") final class RequirementDraft extends Root:
  @JoinTable("Support#RequirementRelated", ownerColumn = "draft_id", targetColumn = "related_id")
  val related = ListProperty[Ref[RequirementDraft]]()
```

* A `ListProperty[Ref[T]]` whose `T` is a root, on a root or an owned entity, is a link like WP11's set
  (`core.LinkMapping` with `positionColumn`). Its table: tenant (where the aggregate is a tenant's), owner, position
  (`integer`, not null), target; the primary key is `(owner, position)`, so a list may hold one reference twice. Keys,
  cascades, the target's index and `@JoinTable` are WP11's.
* `@OrderColumn(name = "position")` names the position column; the default is the stack's name. On a `SetProperty` it
  is refused (a set has no order); a list in an `@Embedded` class is refused as a set is.

## Writing

The difference is by position, as a list's identity is its slots:

| old size `n`, new size `m` | rows |
|---|---|
| position `i < min(n, m)`, target changed | update of the target at `i` |
| `m < n` | delete of positions `m` to `n - 1` |
| `m > n` | insert of positions `n` to `m - 1` |

A move of one element therefore updates the slots between its old and its new place, an append inserts, a removal at
the end deletes; nothing is renumbered that keeps its target. On PostgreSQL the three parts are `with` parts of the
save's one statement (`jsonb_to_recordset` of `{"o", "t", "p"}` rows), each checked against its row count like WP11's;
on SQLite they are steps of the save's transaction. A change of the list alone moves the root's version; the record is
a `PropertyChange` of the id arrays in order (WP11's sets keep sorted arrays). An unloaded list is not compared.

## Loading and querying

As WP11: on access, in chunks of the member's `@BatchSize`, now in position order, with the root's version checked.
The query terms are the same names, `includes`, `includesId`, `hasAny`, `hasNone`, and paths through `each`; on a list
they are extensions of `ListProperty[Ref[R]]` with their own JVM names (`listIncludes` and so on), so the two
families do not clash after erasure.

## A change beside: SQLite skips steps that have nothing to do

A save on SQLite ran every step of the aggregate, also those whose parameter array was empty (a step reads its rows
from that one array and checks their count against it). With a second link member on the conformance article the
count of statements doubled for nothing. `Session.executeSteps` now skips a checked step whose array is empty: it could
touch no row. The conformance save of an order went from ten statements to five on SQLite
(`conformance/golden-sqlite.txt`); PostgreSQL is unchanged (one statement).

## Gates

* `pocTests`, `Wp11bSuite` on PostgreSQL and SQLite: the schema (names, key, keys, the owned entity's `@OrderColumn`),
  append, insert in the middle, removal in the middle, a swap, a move (`ListProperty.move`), a reversal, duplicates,
  positions `0..n-1`, a cut to one, unchanged (nothing recorded, nothing sent), emptied; read back in stored order after
  each; one statement per save on PostgreSQL; the version and the record; an owned entity's list inserted with its
  owner; the query terms; `StillReferenced`; loading in one statement for the session's owners; the DDL manager's create
  and an empty drift on both databases. `Wp11Suite`'s refusal now names `@OrderColumn` on a set.
* G2: four `lists:` lines on all seven runtimes (`conformance/golden.txt`, `golden-sqlite.txt`): an insert and a change
  in one statement on PostgreSQL, two on SQLite (the guard and the position updates).
* Regression: 203 tests, `apiCheck` PASS (fixture MiMa 3, TASTy-MiMa 3), `conformanceCheck` PASS on seven runtimes.

## For WP18

`Support#RequirementRelated` maps as it stands (read from the laboratory's `stack_hibernate`): `draft_id` not null with
a key to `Support#RequirementDraft`, `position` not null with a check `0 <= position`, `related_id` not null, primary
key `("position", draft_id)`. Differences the move's revision makes, each a DDL step:

* the primary key's column order becomes `(draft_id, position)` (the same set; the ORM's order serves the owner's reads);
* `related_id` gets the key to the target the ORM declares (restricting); the stack has none, so the move checks first
  that every `related_id` names a draft;
* the check on `position` (Hibernate's) is dropped: the ORM writes `0..n-1` and its model declares no such check;
* F-W11-1 (the tenant column of link tables) applies where the draft is a tenant's.