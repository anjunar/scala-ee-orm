# A-O14: the ORM behind JAX-RS's JSON module, and the mapper's version hook

Draft 0.41, 2026-12-08. A-O14 of the stack plan (`ANJUNAR-STACK-PLAN.md`), for the stack's port C4; built against
`scala-ee-jax-rs` master's `EntityLoader` and `ChangeCheck` SPI as it is (12.4, 12.7), without changes there. With it,
the JSON mapper's version hook (`Builder.version`, json-mapper a6f467d) is registered by `OrmJson.configure`.

## What is built

A new module `rs-json` (`scala-ee-orm-rs-json`, JVM and JS), so that `scala-ee-orm-rs` stays without the mapper:

| Piece | Point of A-O14 | What it does |
|---|---|---|
| `OrmEntityLoader(session: () => Session)` | 1 | `handles` every root class; `load(tpe, id)` parses the UUID and answers `session().findAll(d, Seq(id)).get(id)`, so an unknown id is `None` (JAX-RS: 404) and a root the session holds already is that instance; `id` is the root's id as text. `OrmEntityLoader.cdi(currentSession)` takes the request's unit's session from CDI's `CurrentSession` (design 6.1). |
| `OrmVersionCheck(check = IfPresent)` | 2 | WP21's rule as a `ChangeCheck`: `check(target, document, context)` calls `OrmJson.checkVersion` for a root before the mapper plans; `forRoot[T](rule)` sets a root's rule (the most specific base class wins, else the application's); `ruleFor(root)` answers it. |
| `StaleProblemsMapper` | hook | an `ExceptionMapper[JsonMappingException]` at priority 4900: the mapper's problem `stale` is 409 (problem details, `/problems/conflict`, the problems as `errors`); any other refusal is JAX-RS's 400 unchanged. |
| `Session.loadedValue(entity, property)`, `loadedValue(entity, PropertyPath)` | 3b | the value one column-mapped property had when the entity was loaded or last saved (the snapshot), `None` for a new entity; a collection or a path deeper than one member is `IllegalArgumentException`. |
| `Session.pendingChanges(root)` | 3a | the save's difference (`EntityChange`s with properties before and after) without its statements; empty after a save. |

`OrmJson`:

* `configure(builder)` registers the mapper's version hook for every root (`.version[Root](_.version)`): a direct
  `mapper.prepare` with another version is refused with the problem `stale` (property, version, current) under every
  input rule, and a version is never written from a document. `configure(builder, versions = false)` is 1.0's mapper.
* `refuseStale(change, root)`: a change refused as `stale` as the ORM's `StaleAggregate` (409 through
  `StaleAggregateMapper`), for code that prepares directly and wants the ORM's exception.
* `checkVersion` and `prepare` stay as WP21 built them. `IfPresent` is now enforced twice when the hook is registered
  (the ORM's check throws first, so the answer is the same); `Required` (a missing version, 428) stays the ORM's,
  since the mapper's hook only compares a version that is there; `Off` turns off only the ORM's check, the hook still
  refuses (`Off` with 1.0's behaviour needs `configure(builder, versions = false)`).

A deployment registers:

```scala
RestApplication.builder
  .resources(...)
  .providers(Reflection.of[StaleAggregateMapper], Reflection.of[VersionRequiredMapper], Reflection.of[StaleProblemsMapper])
  .register(OrmUnitOfWork(db, scopes))
  .register(new OrmSessionBinder)
  .register(JsonMapperFeature(OrmJson.configure(builder).build()).loader(OrmEntityLoader.cdi(currentSession)).check(OrmVersionCheck()))
```

## Decisions taken here (ordinary design)

* A module of its own rather than a dependency of `orm-rs` on the mapper: an application with REST and no mapper keeps
  `orm-rs` light.
* JAX-RS's `EntityLoader.load(tpe, id)` gets no request context, so the loader takes a supplier of the request's
  session; with CDI that is `CurrentSession`. Reported to JAX-RS (below, "what JAX-RS would need").
* 409 for a stale document comes from the ORM's check running before the mapper; `StaleProblemsMapper` covers the
  hook's refusal where that check is off or absent. It does not replace JAX-RS's mapper for other problems; it answers
  them exactly as that one does (an application that changed the problem types with `problemTypes` registers an
  instance with the same two types).
* Point 3: both reads, since the stack's seven `within` frames want one old value (`val priorStatus = request.status`),
  and a rule about "what changes" wants the difference. Neither sends a statement.

## The trap of the stack's port C4

A rule written in the resource method sees the entity as the document left it: the audit's run 7 had a blocked user
unblock themself with their own document. Two places see the state before the document:

1. A `ChangeCheck` (as `OrmVersionCheck`): it runs between loading and applying, with the loaded target and the
   document. A rule there refuses before anything changed (the audit thread's 403).
2. In the method, `Session.loadedValue(user, "blocked")` answers the loaded value after the document was applied, and
   `pendingChanges` names what the save would change.

The stack's rules that decide whether a change is allowed belong in (1); the `within` frames that only compare old
and new (`priorStatus`) can use (2).

## Verification

`Ao14Suite` (4 cases) and `Wp21Suite` (3 cases, extended):

| Case | Shows |
|---|---|
| a prepared change | `PUT /ao14/orders/{id}` with `PreparedChange[Order]` through `OrmUnitOfWork` and CDI: the target is the session's instance (`find` answers the same object), `loadedValue` the note before the document, `pendingChanges` the note's change, one save, version + 1; an unknown id 404 |
| the version rule | a stale document 409 with the ORM's message before the mapper; no version under `IfPresent` 200; `forRoot[Order](Required)` 428; `ruleFor` prefers the root's rule |
| the state before | `loadedValue` and `pendingChanges` send no statement; an unloaded collection is refused; a new order has no snapshot and is `Inserted`; after the save nothing is pending |
| the hook alone | `OrmVersionCheck(Off)`: the mapper's `stale` is 409 through `StaleProblemsMapper`, 400 without it; a wrong type stays 400; nothing saved |
| `Wp21Suite` PostgreSQL and SQLite | the gap with the 1.0 mapper (`versions = false`); the hooked mapper's direct `prepare` refuses a stale document (`stale`), `refuseStale` throws `StaleAggregate`, nothing applied; then WP21's cases; `Off` with the hook still refuses |

## Run

`pocTests/testFull` with both pilots: no failure, 175 passed lines (171 before, plus `Ao14Suite`'s 4); `apiCheck` PASS (every 1.0 module MiMa 0 and TASTy-MiMa 0 against 1.0.x; the additions to `Session` and `OrmJson` are compatible); `conformanceCheck` PASS.
