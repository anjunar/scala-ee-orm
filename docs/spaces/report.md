# Spaces of a tenant (2.1)

Drafts 0.79 and 0.80, 2026-12-31. For applications in which every member of one site has an area of
their own. The design is `docs/ARCHITECTURE.md` 8.1.1; the owner's decisions of the same day are the first table.

| Decided by the owner | |
|---|---|
| Members' data is separated in the ORM, as tenants are, not by conditions the application writes | a second level below the tenant |
| Its name | `space`: `@SpaceScoped`, the column `space`, the third value of `SessionScope` |
| Its type | `uuid`; a site's own content has the all-zero one |
| Reading across the spaces | a mode of its own in the ORM, for typed queries too |

What an application writes:

```scala
@TenantScoped @SpaceScoped
final class Page extends Root:
  @Unique val slug = Property("")              // unique within a space
  @UniqueAcrossSpaces val alias = Property(Option.empty[String])

db.sessionIn(SessionScope(tenant = Some("berlin"), space = Some(area))):
  Session.current.query[Page].where(_.slug === "start").list

db.sessionIn(SessionScope.everySpace("berlin")):  // read only
  Session.current.query[Page].joinWhere[Area]((p, a) => p.space === a.id.col).list
```

## What is new

| Where | What |
|---|---|
| `api` | `@SpaceScoped`, `@SpaceScoped(default)`, `@UniqueAcrossSpaces`, `TableSource.isSpaceScoped`, `p.space` in a query (`Expr.SpaceOf`) |
| `SessionScope` | `space`, `everySpace`, `SessionScope.everySpace(tenant)`; `SessionScopes.of(locales, tenant, space)` |
| `Session` | `spaceOf(root)`, `spaceOfValue(value)`, `queryOf(descriptor)`, `deleteMatching(descriptor, condition)`, `deleteSpace(space)` |
| `Database` | `spaceRoots` |
| `DataChange` | `space`, also in `render` and `parse` |
| `spi.Dialect` | `bind(sql, params, everySpace)`, `uuidPlaceholder`, both with a default, so a dialect of 2.0 goes on |
| `ddl` | `SpaceMigration.backfills` |

A statement's text has two more tokens. `__ORM_IN_SPACE[r]__` stands for the condition on the row `r` and becomes
`r."space" = $n` for a session of one space and `true` for one that reads every space; `__ORM_ROW_SPACE[r]__` stands at the
end of a root's row and becomes the space there only for the second. So there is one text for each root as before, it cannot lose
its tenant with its space, and the two forms are each made once per text (`Database.bind`).

## What was run

On Linux (x64), JDK 25, Node.js 26.15, PostgreSQL 19.0, SQLite 3.

| | Result |
|---|---|
| `SpacePostgresSuite`, `SpaceSqliteSuite`, the same cases on both: columns and keys of every table; two spaces of a tenant and one space value in two tenants, by loads, collections of collections, links, joins, `exists`, bulk statements, `elements`; no statement without a space; a reference, a link and an owned entity's link to another space refused by the database; unique values; a hierarchy and a case-class root; `sql"…"`; the read mode and its refusals, in transactions and a unit of work; deleting one space through `spaceRoots`, and with `deleteSpace`: roots that refer to each other and to themselves, by columns, links and owned entities, from another space's session, with the tenant's root it is named by, and refused where a row without a space names one of its roots; live queries; tables with rows that get a space, with a backfill and with a default | passed |
| `ChangeRelaySuite`, one more case: another space's change runs nothing on the other server, and of 200 spaces that change at once none is lost | passed |
| `PolicyConditions` over a root with a space (PostgreSQL) | passed |
| `pocTests/testFull`, the pilots | passed |
| `conformanceCheck` with three more lines: HotSpot, Node.js on WebAssembly, SQLite on both and in the browser's worker code on Node.js | equal to the golden files |
| `apiCheck` against 2.0.0, `reflectionCheck` | PASS |

The native image was not built where this was written; the checks of the pull request do it.

## A default space

An application whose tables get a space in one release may have to go back to the release before. That one names no space in
its statements, so without more it could not write a row any more. With `@SpaceScoped(default)` the database fills the column
in, and the version before works on as if nothing had changed. The suites run it with a class of the same tables that knows
no space: it adds, changes and deletes aggregates with owned rows and links; its unique value is refused twice as ever; a
reference to a row of another space is refused by the database; and afterwards the version with spaces starts with nothing to
migrate. Without the default (`SpSiteV2`) the version before is refused its first row.

What it does not keep apart: the version before reads the rows of every space, since it does not know of any. As long as there
is a way back, only the default space may have rows, or those of the others are visible there.

## Notes

* **S-F1.** A tenant's table that a declared `sql"…"` names with its schema (`public.page`) passes the shadow by and is read for
  every tenant, since D4. For a table with a space such a name is refused. For a tenant's it is as it was: refusing it
  could break an application of 2.0. The owner decides.
* **S-F2.** A table with a space keeps the key `(tenant, id)` beside `(tenant, space, id)`, one more index to write. It is the
  target of references from tables without a space, and without it such a reference would change the key of the other table.
* **S-F3.** Raw SQL in a session without a space is refused on every table with one, while a session without a tenant may
  read every tenant's rows (8.1). The owner has not decided this; it is the narrower reading, and what reads across the
  spaces on purpose has `SessionScope.everySpace`.
* **S-F4.** `p.space` needs a `Root`; a case-class root's space is `Session.spaceOfValue` or a declared `sql"…"`.
* **S-F5.** 2.0 dropped a cascade's change of another tenant: deleting a root without a tenant in one tenant's session takes rows
  of others along, and their live queries did not hear of it. Fixed with the same rule as a space's
  (`Writes.change`).
* **S-F6.** `deleteSpace(space)` goes through every described root with a space. A program whose classes describe more tables than
  its database has, as a test of one feature may, says which there are: `deleteSpace(space, model)`.
