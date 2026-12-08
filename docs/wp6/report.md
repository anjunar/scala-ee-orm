# WP6 of 1.1: the owner pointer `@Owner` (Q-O15, 14.3; draft 0.32)

The plan's package WP6 (`ORM-1.1-PLAN.md`), on Property 1.1's containment hook (XR-O5, Property 48e492c). Its first
part: the annotation, the mapping's checks, the hooks, loading and the save's check. Moves between owners, G2's lines
on the other runtimes and the pilot's relations follow.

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
| `Wp6PostgresSuite`, `Wp6SqliteSuite` (four cases on both) and `Wp6HookSuite` | 9 passed |
| `pocTests/testFull` | 127 passed |
| `pilotUser/testFull`, `pilotGallery/testFull` | 6 and 3 passed |
| `apiCheck`, `conformanceCheck` | PASS, PASS |
