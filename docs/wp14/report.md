# WP14: lifecycle callbacks (1.1, A-O5, F-UP5)

Draft 0.49, 8 December 2026, after WP15's locks and before the rest of WP13 (the coordinator's order of 21:40Z). As
decided in D-S3: traits the entity mixes in, one method each, called by the session; typed and opt-in, no annotation
lookup. They replace the stack's `@PrePersist`/`@PreUpdate` (9 uses: `AbstractGlobalEntity`'s stamp, `User`'s nickname
key, blog comments, media) and `@PostLoad` (3: derived flags of settings and posts); the stack has no `@PreRemove`.

## What is built

| Trait | Called | Where |
|---|---|---|
| `BeforeSave.beforeSave(inserting: Boolean)` | before a save writes: each owned entity it inserts or changes, then the root, last, whenever anything of the aggregate is written; `inserting` for one new to the database | `api/…/Callbacks.scala`, `Session.write` |
| `BeforeDelete.beforeDelete()` | on the root before `Session.delete` sends its statement | `Session.delete` |
| `AfterLoad.afterLoad()` | after a root or an owned entity is filled from a row: `get`, `find`, queries, collections loaded on access, refreshes, read-only sessions | `Session.fill` |

`Database.hasBeforeSave(base)` tells, once per aggregate type, whether any class of it (variants and owned entities
included) is a `BeforeSave`; only those saves diff the aggregate once more before writing.

## Decisions (mine, recorded)

1. **One diff ahead.** The session asks `pendingChanges` (the save's own diff, side-effect free) which entities the
   save would insert or change, calls their callbacks, then validates and diffs again for the write. So a value a
   callback sets is validated and written, and an unchanged aggregate gets no call and no statement: a `modified` stamp
   does not turn every save into a write. The cost is a second diff in memory, for aggregates with callbacks only. An
   entity a callback changes that the save would not have written gets no call of its own (one pass, no fixpoint).
2. **The root after its parts, whenever the aggregate is written.** Every write bumps the root's version, so the root
   counts as changed when only a part changed: its stamp moves too. That differs from Hibernate, where a part's change
   leaves the root's `@PreUpdate` uncalled; for the stack's `modified` it means "the aggregate changed", which is what
   its screens show.
3. **`inserting`** in place of two traits for persist and update: the stack's callbacks do the same work in both but
   for one line; one method each, as D-S3 says.
4. **`BeforeDelete` on the root only.** The owned rows go by `ON DELETE CASCADE` without being loaded; calling their
   callbacks would load the whole aggregate on every delete. A root's callback walks its parts where it must.
5. **`AfterLoad` after the snapshot.** A column it sets is a change the next save writes (as JPA's `@PostLoad` makes an
   entity dirty); derived state belongs in `@Transient` members, which are no change. It runs during hydration, so it
   must not touch a collection that is not loaded.
6. **Not on bulk statements** (`update`, `deleteWhere`), as JPA's callbacks are not on JPQL bulk statements.

## Tests

`Wp14Suite` (4): before a save, the new parts, then the root, with what they set in the database (`key`, `stamped`),
no call and no statement for an unchanged save, the changed part then the root, an added part and a changed root;
after a load by `get`, by a query, by a collection loaded on access and in a read-only session, derived `@Transient`
state no change; before a delete on the root, none on `deleteWhere`; `hasBeforeSave` for an aggregate with and without
callbacks. G2: `callbacks: loaded true; key world; unchanged saves false; saves 2` on all runtimes.

The user pilot's `Saving` is gone: `AbstractGlobalEntity` is a `BeforeSave` that sets `modified`, `User` adds its
nickname key, and the pilot saves with `Session.save` (F-UP5 closed; `pilotUser/testFull` 6 of 6).

## The stack's migration

| JPA | 1.1 |
|---|---|
| `@PrePersist @PreUpdate def stamp()` | `extends … with BeforeSave`, `def beforeSave(inserting: Boolean)` |
| `@PrePersist` only | `if inserting then …` |
| `@PostLoad def markSecrets()` | `with AfterLoad`, `def afterLoad()`; the flag a `@Transient` member |
| `@PostPersist @PostUpdate` of the same method | call it at the end of `beforeSave` too: the values are those written |

The platform's stamp call (the `Saving.save` pattern) goes away with the stack's ORM dependency at this commit.