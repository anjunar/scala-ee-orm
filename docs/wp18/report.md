# WP18: the stack's data (A-O6, F-UP15, D-I5, F-C4-1)

Done 2026-12-09, draft 0.63, **on the laboratory only**: a copy of `stack_hibernate` (the stack's real Hibernate
schema, no data, made by its `LaboratorySchema`) cut to the user pilot's tables and given synthetic rows of two sites.
A run on real data, or on a copy of production (E2), needs the owner's yes.

## How the move runs

1. `new DdlManager(db).adoptLive()` records the database as it is (PostgreSQL's catalogue) as revision 1.
2. `migrate(MigrationOptions(approvals, hooks), roots*)` plans revision 2 from it to the application's ORM model and
   runs the move's hooks in the same transaction, with the history's row; any failed check rolls all of it back.

## What was built (module `ddl`)

| Piece | What it does |
|---|---|
| `DdlManager.adoptLive()` | Revision 1 is the live schema, not a model: Hibernate's tables, keys and checks as they are |
| Planner: adopted names | A table or column without a stable id (every adopted one) matches the target's of its name whose id no previous item has. Without this every table was dropped and created anew |
| `timestamp(6)` | The catalogue says `timestamp(6) without time zone` for Hibernate's columns; precision 6 is the default, so `Schema.canonical` makes it `timestamp …` (also `with time zone`, `time`). Without this every `created` and `modified` was a refused type change |
| Primary key in another order | Hibernate's `Core#UserMembership` has `(role_id, user_id)`, the ORM's link table `(user_id, role_id)`: the same columns in another order are dropped and added, no longer refused |
| `Hook(fills, converts, approvals)` | What a hook fills needs no backfill (added nullable, `not null` after the hooks); what it converts is no refusal (the old column renamed `<column>#old`, `HookContext.convertedFrom`, the new one added, the old one dropped after the hooks); its approvals block the plan like `drop:`. On PostgreSQL a revision with hooks runs additions, hooks, then drops: a hook reads what the revision drops. SQLite refuses hooks that fill or convert |
| `HibernateMove.ownedToOne` | F-UP15: `User.info_id` → `UserInfo.user_id` (and `address_id`). Refuses where two owners name one child (Hibernate's unique key normally prevents it) or a required key would stay empty (an orphan) |
| `HibernateMove.linkTenant` | A-O1: the link tables' new `tenant` from the owner's row |
| `HibernateMove.largeObjects` | F-C4-1: `Core#Media.data`, `preview_data` from `oid` to `bytea` with `lo_get`, every row checked (length and SHA-256 against the object), then `lo_unlink` once per object (rows may share one) with `unlink:Core#Media.data`; `unlink = false` leaves them for `vacuumlo` |

## What needed no recipe

| Item | Why |
|---|---|
| `timestamp` or `timestamptz` (D-S2) | The 434 `timestamp` columns stay (`LocalDateTime`), the 17 `timestamptz` too (`Instant`) |
| `dtype varchar(31)` | Becomes the ORM's `text` discriminator by a widening, values unchanged |
| composite tenant keys | The 64 foreign keys of two columns and the keys led by the tenant are constraints: the planner drops and adds them |
| owner keys named after classes (F-UP8) | `@Column` on the collection names the existing column (`email_id`) |
| translations (D-I5) | `I18nMigration.fromHibernateI18n` (WP2); its table may now be dropped in the same revision |

## The rehearsal (`pilot/user`, `Wp18Suite`)

The pilot's model (users with info, address, e-mails, credentials and their roles, memberships, flow tokens, media)
over the copy: the plan holds exactly the expected approvals and no other blocker; after the move the history records
the five hooks, the live check finds no drift, no large object is left, no `#old` column, and the ORM reads every row
in each site's session (a 70,000-byte image and its preview byte for byte, a large object two rows shared) and saves
the moved aggregate. Refused and rolled back, nothing recorded or changed: two owners of one child, an orphan child,
unlinking without its approval; without unlinking the objects stay.

The pilot's media stand-in now uses the application's table `Core#Media` with its columns.

## Findings for the stack (C4.4)

* **F-W18-1** The move drops the audit columns `created`, `modified`, `version` of the owned tables (`Core#Address`,
  `Core#Credential`, `Core#Email`, `Core#UserInfo` in the slice): an owned entity has none in the ORM (3.1). The
  values are lost unless the stack keeps them as members; the approvals `drop:<t>.created` etc. say so.
* **F-W18-2** The tenant columns widen from `varchar(40)` to `text` unless the model says `@Column(length = 40)`.
* **F-W18-3** `created` and `modified` become `not null`: rows Hibernate left with null need a backfill.
* **F-W18-4** The whole schema is one revision: the stack's model must be complete (every table it keeps) before the
  move, and every table it leaves needs `drop:`. Rehearse the full schema on a copy with data (E2) before production.
* **F-W18-5** (fixed, found on the stack's backup of 2026-12-11) A key the move drops before the hooks can carry a
  foreign key of a table it drops after them: `hibernate-i18n`'s translation tables reference their entity's
  `(id, tenant)` key, and PostgreSQL refuses the key's drop (2BP01); so it refuses a dropped table that another dropped
  table references (`Blog#Post#Translation_Media`). `DdlBackend.releases` drops such foreign keys first on PostgreSQL
  (the tables stay for the hooks); the planner orders every foreign key's drop before the other drops of keys and
  indexes. `DdlPostgresSuite` checks it, with a hook and without.
* **F-W18-6** (fixed, the same backup) A required localized member whose row has no language (`{}`, as
  `I18nMigration.emptyObjects` leaves a row Hibernate had no translation for, 3,076 on the backup) read as
  null, and its codec refused it, so every page with such a section failed. The chain of D-I3 now ends in the empty
  text for a member that is not optional (`Statements.localizedRead(…, required)`, SQLite's too), in loads and in
  queries; an optional one still reads `None`. `Wp2Suite` checks both databases.