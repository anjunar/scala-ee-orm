# WP6 of 1.1: the owner pointer `@Owner` (Q-O15, 14.3; drafts 0.32, 0.34)

The plan's package WP6 (`ORM-1.1-PLAN.md`), on Property 1.1's containment hook (XR-O5, Property 48e492c). Both parts are built: the annotation,
the mapping's checks, the hooks, loading, the save's check, moves within an aggregate, and G2's lines.

## The precondition

`Wp6HookSuite`, the coordinator's condition before building: inside `Property.batch` the hook fires at each mutation,
before the batch's next statement, for a list, a set and a `Property[Option[E]]`. It passes, so the ORM sets the pointer
inside the mutating call, as 14.3 says.

## What it adds

```scala
final class Track extends Entity:
  @Owner val album = Property[Option[Album]](None)
```

| Item | Behaviour |
|---|---|
| Mapping | the pointer is no column (the row's parent column is the key); refused with a `MappingException` on a root, as a `Ref`, at a class other than the holder's owner, twice in one class, in an `@Embedded` class, or on a variant only; `ormValidate` reports these as **ORM007** |
| Adding | `add`, `insert`, `setAll`, a set's `add`, `Property.set(Some(e))` set `Some(owner)` at once, also inside `Property.batch` |
| Removing | `remove`, `clear`, `setAll` without it, replacing a to-one: `None`, but only if it still points at this owner and a list does not still hold it |
| A new element | entering a hooked holder, its own holders are hooked and what they hold gets its pointer, at every level |
| Loading | an owned to-one with its owner, a collection when it loads, at every level |
| A new aggregate | the ORM meets it at its first save, which sets every pointer; `session.track(root)` does it earlier |
| Saving | a pointer that points elsewhere is an `IllegalStateException` before any SQL; it is never in a diff or a `PropertyChange` |
| Cost | none for an aggregate without `@Owner` (`EntityMapping.hasOwnerPointers`) |

## The second part: moves and G2

| Item | Behaviour |
|---|---|
| A move within the aggregate | removing an element from one owner and adding it to another (in either order) keeps its id: the save turns the delete and the would-be insert into one update of the row's parent column (and position, and changed columns), so what the element owns stays; `saveChanges` reports it as `Updated` with a change of the parent column (`track_id`) |
| Into a new owner | the new owner is inserted by the same save; the update names it (PostgreSQL: the statement's own inserted rows; SQLite: the steps run in the tree's order) |
| Refused | a move to another aggregate (also in one `saveAll`), and a move out of an owner this save deletes ("save the move first"), both `IllegalArgumentException` before any SQL |
| Statements | the element update of both dialects sets the parent column from `__owner` and matches the row by `__from` when the diff names one |
| G2 | `conformance` gives `CLine` an `@Owner`; three lines (set on load, set at add inside `Property.batch`, unset on remove) are equal on the JVM, in the native image, on Node.js (WebAssembly with JSPI) and for SQLite on Node.js in memory |

Not done here: the pilot's owned `mappedBy` relations (WP6's last gate item) move to `@Owner` with the pilot's next round,
since `pilot/user` has none and `pilot/gallery` keeps its copy of the application unchanged.

## Decided on the way (by recommendation, the owner's delegation)

* **A new aggregate.** Nothing tells the ORM that an application constructed `Album()` and added tracks to it, so its
  pointers are set at the first save (or `session.track`). 14.3's "from the moment it is added" holds for every
  aggregate the ORM has met: loaded, saved or tracked, and for every new element added to one. The other way, a hook in
  each entity's constructor, would need code in the application's classes.
* **Which holders are hooked.** Only those whose elements have `@Owner`. A session remembers the new entities it hooked
  (by identity); a loaded or saved one has a snapshot. A holder hooked by an earlier session keeps that hook, which
  holds no session.
* **The pointer's write** is an ordinary `set`, skipped when it already holds the same instance, so listeners hear a
  real change only.

## Verification

| Run | Result |
|---|---|
| `Wp6PostgresSuite`, `Wp6SqliteSuite` (five cases on both) and `Wp6HookSuite` | 11 passed |
| `pocTests/testFull` | 133 passed |
| `pilotUser/testFull`, `pilotGallery/testFull` | 6 and 3 passed |
| `apiCheck`, `conformanceCheck` | PASS, PASS |

## F-C4-6: an element's index in its list, `@ListIndex` (2026-12-09)

The stack's port found it: an owned ordered `ListProperty` owns the `position` column, so an element member named
`position` was a `MappingException`, and the element could not read its index either, since `AfterLoad` ran before the
list was filled.

* `@ListIndex val position = ListIndex.property()` (api): a `ReadOnlyProperty[Int]`, -1 until the ORM sets it. It is no
  column, so its name may be `position`. The ORM sets it from the list when it loads the list, and before every save
  for every loaded list of the aggregate (before `BeforeSave`, which sees it). The member's value is never written: the
  row's `position` comes from the list as before. Declared read-only, Property's resolution says so, and the mapper
  reads it as read-only (9.2) and writes it.
* Refused (`MappingException`): on a root, in an `@Embedded` class, on an element of a set or an owned to-one member,
  and as a writable `Property` or another type than `Int`.
* Between saves the index is not followed: after an in-memory reorder it is the index of the last load or save. A
  listener on the list is the application's if it needs it at once.
* `AfterLoad` of an owned entity now runs once the collection that holds it is filled, its `@Owner` set and its
  `@ListIndex` set (also for an owned to-one entity); a root's as before, after its snapshot.
* `W46Suite` (PostgreSQL and SQLite): the index before and after the first save, on load (`AfterLoad` sees its index and
  the filled list through `@Owner`), after a reorder with an insert and a remove, after a remove at the front; no
  column of its own, read-only to Property's resolution; the refusals.

**The stack's move:** replace the `@Transient` mirror kept in `onChange` with `@ListIndex val position =
ListIndex.property()` and delete the listener; code that read the mirror reads `position.get`. Code that wrote the mirror
has nothing to write: the list's order is the index. A rename of the member is free, the column stays `position`.

## F-C4-13: when the pointer is set (2026-12-09, draft 0.69)

The stack saw an `@Owner` pointer empty after `add` and before the save. `Wp6Suite` now checks every case right after
`add` and after `remove`, on PostgreSQL and SQLite:

| Case | Pointer right after `add` |
|---|---|
| A new child added to a loaded root (`get`, a query, a read-only session) | set; unset on `remove` |
| Its own new child, added before or after it entered | set |
| A new child of a loaded owned element (element inside element) | set; unset on `remove` |
| The owned to-one, a set | set; the replaced or removed one unset |
| A root after `session.track(root)` or its first save | set from then on |
| **A new root no session has met** | **empty until `track` or the save** |

The ORM keeps the pointers with Property's containment hook (`holder.containment(hook)`, 7.10), which is per holder
instance. A session installs it on every holder of an entity it loads, saves, tracks or meets in a hooked holder.

A root the application builds with `Album()` is never seen by the ORM until then. Its holders are created in the
subclass's body, after `Entity`'s constructor has run, and Property calls nothing when a holder is created. So no
code of the ORM can hook them without a change in scala-ee-property.

What Property would need is either of these:

* **A construction-time hook factory:** a holder created while an owner is being constructed asks a registered factory
  for its containment hook, given the owner instance and the holder's member.
* **A holder that knows its owner at creation,** for example an owner context in `ListProperty()`, `SetProperty()` and
  `Property()`.

Until then, a new aggregate gets its pointers at `session.track(root)`, at its first save, or once a hooked holder
takes it in.
