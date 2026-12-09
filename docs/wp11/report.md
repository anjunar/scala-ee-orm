# WP11: many-to-many, `SetProperty[Ref[T]]` in link tables

Draft 0.44, 2026-12-08. The package is in `ORM-1.1-PLAN.md` (WP11; the stack plan's A-O1, the pilot's F-UP2). A set of
references to other aggregates' roots is a link table of the owning aggregate (3.2): written with the aggregate's save,
under its version, loaded on access in chunks, and a path of the query language. The owner was away ("Kläre so viel
wie möglich selbst"); the design decisions below are mine, none of them hard to revisit before 1.1 is published.

## The mapping

```scala
@Table("Core#Credential") abstract class Credential extends Entity:
  @JoinTable("Core#Credential_Core#Role", ownerColumn = "Credential_id", targetColumn = "roles_id")
  val roles = SetProperty[Ref[Role]]()
```

* A `SetProperty[Ref[T]]` whose `T` is a root, on a root or on an owned entity at any depth, is a link
  (`core.LinkMapping`). A variant's link is declared on its base (the table is the base's).
* Its table: the tenant column where the owner's aggregate is a tenant's (8.1), the owner's column, the target's
  column; the primary key is the pair. The key to the owner cascades (removing the owner, or the owned entity, removes
  its links); the key to the target restricts, so deleting a linked target is `StillReferenced`. Both keys go through
  the tenant where the side is a tenant's, so a link to another tenant's row is refused by the database. The target's
  column is indexed (the reverse lookups of queries and deletes).
* Default names: `<owner table>_<member>`, `<owner class>_id`, `<member>_id` (snake case). `@JoinTable(name,
  ownerColumn, targetColumn)` gives the application's: the stack keeps its join tables' names.
* Refused, with a `MappingException`: (a `ListProperty[Ref[T]]` until WP11b, which maps it, see F-W11-2),
  a link in an `@Embedded` class, a target that is no root, a name that clashes with another table or the tenant column.
  A schema needs the targets among its roots, as for any reference.

## Writing

The link table belongs to the aggregate: its rows are written in the save's statement (PostgreSQL: data-modifying
`with` parts over `jsonb_to_recordset` of `{"o": owner, "t": target}` rows; SQLite: steps of the same save, each checked
by its row count). The difference is by the sorted set of target ids: references are values, and `Ref(id)` and
`Ref.of(entity)` are unequal values with the same id, so the session compares ids, never references.

* A change of the links alone is a change of the aggregate: the root's version moves, under the same guard as any
  other change (a concurrent writer gives `StaleAggregate`).
* `EntityChange`: a `PropertyChange(member, before, after)` with the sorted id arrays, in the owner's `Updated` record
  (the root's, or the owned entity's under its path). An insert reports the links as properties of the `Inserted`
  record.
* An empty reference in the set is refused at the save (`IllegalArgumentException`); nothing is sent.
* Unchanged links send nothing; an unloaded link set is not compared (it cannot have changed).

## Loading

A link set is not loaded with its owner. The first access loads it, and with it the link sets of the same member of
the session's other unloaded owners, `@BatchSize` of the member at a time (the owned collections' rule, 4.2). The rows
come with the root's version: where it differs from the version the session read, the aggregate changed since, and the
access throws `StaleAggregate` instead of mixing two states. The references are bound to the session (`get` loads the
target through it).

## Querying

| Term | Means |
|---|---|
| `a.roles.includes(role)` | the set holds a reference to `role` |
| `a.roles.includesId(id)` | the same by id |
| `a.roles.hasAny`, `a.roles.hasNone` | the set is not empty, is empty |
| `exists(a.roles.each.get.name === "admin")` | a path through the link to the target's members |
| `exists(a.keys.each.roles.each === ref)` | a path ending at the link, compared with a reference; through owned entities |

The plan wrote `contains` and `isEmpty`. `SetProperty` has members of those names already (`contains(value)`,
`isEmpty`, the collection's own, in property 1.0's binary interface): an extension of the same name is never chosen,
so the query terms need names of their own. `includes`, `hasAny` and `hasNone` read as conditions and cannot be
confused with the collection's in-memory answers.

## Gates

* `pocTests`: `Wp11Suite` on PostgreSQL and SQLite: the schema (names, keys, cascade, index, tenant), insert, loading in
  chunks (one statement for three owners), change and its record, the version, links of an owned entity, every query
  term, a stale aggregate, an empty reference, a linked target `StillReferenced`, the owner's links removed with it, a
  tenant's links and the refused link to another tenant's row.
* G2: four `links:` lines on all seven runtimes (`conformance/golden.txt`, `golden-sqlite.txt`); loading is one
  statement on both databases, a change one statement on PostgreSQL and three steps on SQLite.
* The user pilot: `Credential.roles` and `User.membershipRoles` are `SetProperty[Ref[Role]]` in the application's join
  tables (`Core#Credential_Core#Role (Credential_id, roles_id)`, `Core#UserMembership (user_id, role_id)`, read from the
  laboratory's `stack_hibernate`). `UserAdministration` adds and removes references, `Role.byIds` is gone,
  `User.activeAdministrators` is a query of the language, `User.expiredRegistrationIds` asks the roles and the empty
  membership set in the language (its credential-type test stays SQL, F-UP9). `Credential.countByRole` counts link rows
  in SQL: the query language counts roots, not owned entities. F-UP2 is closed (`pilot/README.md`).

## Findings

* **F-W11-1 (for WP18):** the stack's join tables have no tenant column; the ORM's link tables of a tenant's aggregate
  have one, and their keys go through it (8.1). The move adds the column and fills it from the owner's row before the
  keys are created: a DDL hook per join table, in the revision that adopts them.
* **F-W11-2 (done in WP11b, `docs/wp11b/report.md`, draft 0.46):** `Support#RequirementRelated (draft_id, related_id, position)`
  is an ordered list of references, which the stack needs for the port. WP11 refuses `ListProperty[Ref[T]]`; WP11b maps
  it to a link table with a position column (`ORM-1.1-PLAN.md`).
* **F-W11-3 (for WP18):** of the stack's other join tables, `Blog#Post_Blog#Comment`, `Blog#Comment_Blog#CommentReply`,
  `Blog#Post_Media`, `Blog#Post#Translation_Media`, `Blog#Post_Tag`, `Support#TicketCommentMedia`,
  `Core#EntityView_Core#ManagedProperty` and `Core#ManagedProperty_Core#User` are links or owned collections kept in a
  join table, depending on what owns the target; the ones to roots map to `@JoinTable` as above, the ones to owned rows
  become foreign keys of the owned table in the move.

## F-C4-13: any or all of several ids (2026-12-09, draft 0.69)

The stack's support move needed "the draft relates to one of these": `where(d => ids.exists(id => d.related.includesId(id)))`.
A query cannot read that: Property's `PathCapture` refuses a path inside a further lambda, so the stack used `hasAny`,
`forUpdate` and filtered in memory. The new terms keep the ids a value of the query.

* `includesAnyId(ids)`: one `exists` over the link table with `target in (<the ids as one JSON array parameter>)`, the
  same `In` as `isIn`. No ids: false.
* `includesAllIds(ids)`: one `exists` per distinct id, joined by `and`. No ids: true (`not exists` of an empty `in`).

Both are on `SetProperty[Ref[T]]` and `ListProperty[Ref[T]]`, on PostgreSQL and SQLite (`Wp11Suite`, `Wp11bSuite`). Like
`includesId`, each opens its own `exists`, so it is a term of the root's links; an owned entity's links are walked with
`exists(a.keys.each.roles.each.get…)`.

The refusal message is `PathCapture`'s, in scala-ee-property. Naming these terms there is a request to Property: the
ORM does not change it.
