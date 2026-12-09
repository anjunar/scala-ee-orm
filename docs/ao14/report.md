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
| `Session.loadedValue(entity, property)`, `loadedValue(entity, PropertyPath)` | 3b | the value one column-mapped property had when the entity was loaded or last saved (the snapshot), `None` for a new entity; a reference answers the snapshot's `Ref`, not its id: `loadedValue(user, PropertyPath[User](_.manager)).flatMap(_.id)` (F-C4-4); a collection or a path deeper than one member is `IllegalArgumentException`. |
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
| the hook alone | `OrmVersionCheck(Off)`: the mapper's `stale` is 409 through `StaleProblemsMapper` and, without it, through JAX-RS itself; a wrong type stays 400; nothing saved |
| `Wp21Suite` PostgreSQL and SQLite | the gap with the 1.0 mapper (`versions = false`); the hooked mapper's direct `prepare` refuses a stale document (`stale`), `refuseStale` throws `StaleAggregate`, nothing applied; then WP21's cases; `Off` with the hook still refuses |

## Run

`pocTests/testFull` with both pilots: no failure, 175 passed lines (171 before, plus `Ao14Suite`'s 4); `apiCheck` PASS (every 1.0 module MiMa 0 and TASTy-MiMa 0 against 1.0.x; the additions to `Session` and `OrmJson` are compatible); `conformanceCheck` PASS.

## Follow-ups (JAX-RS, 2026-12-08)

* JAX-RS answers the mapper's problem `stale` with 409 itself (its 1.1, after jax-rs f1df976), also for
  `PreparedChange`; `StaleProblemsMapper` stays, documented as optional, for a JAX-RS that does not. The case without
  it in `Ao14Suite` gets 409 from JAX-RS itself (jax-rs a373fec, its 1.1.0-SNAPSHOT of 2026-12-08 19:39).
* `EntityLoader.load` gets no request context (a path parameter goes through a `ParamConverter`, as in Jakarta). With
  CDI, `OrmEntityLoader.cdi(currentSession)`; without CDI, `OrmEntityLoader.onThread(db)`: the session of the unit of
  work this thread opened for `db`, `UnitOfWork.current(db)` (new in core). The thread holds a cell that the unit
  empties when it ends, so an ended session is never kept alive, and a unit opened inside another hands the thread
  back to the outer one. JAX-RS converts path parameters on the request's thread, so `OrmUnitOfWork` or `OrmFilter`'s
  unit is found; no request-aware converter seam is needed. Tested without CDI in `Ao14Suite` (a PUT through
  `OrmUnitOfWork` and `onThread`, 200 and 409; the thread holds nothing afterwards) and `UnitOfWork.current` itself
  (nesting, another database, another thread).
* The client's baseline: D (the whole document with its version) is decided and built in JAX-RS; A (a slot in the
  object) is the later option for change-only documents (`ORM-1.1-PLAN.md`, A-O14).
* A client's mapper (the audit thread's run of 2026-12-08, `run-client-with-version-hook.log`): `OrmJson.configure`
  is the server's mapper and registers the version hook, so it never takes a version from a document; a client built
  the same way kept version -1 on every object it read from the server's answers, and every save was 409.
  `OrmJson.configureClient(builder)` (the identities, the reference adapter and the owner pointers, no version hook;
  the same as `configure(builder, versions = false)`) is the client's entry, and `configure`'s documentation says so.
  `Wp21Suite` shows the client taking the server's version and the server's mapper not taking it.

## F-C4-12: the providers as CDI beans (2026-12-09, draft 0.70)

Found by the stack: JAX-RS's CDI module (`RestCdiExtension`) adds every concrete `@Provider` without a scope of its
own to discovery as a `@Singleton` bean, and CDI builds a bean with its primary constructor unless another carries
`@Inject` (ADR-C16). `StaleProblemsMapper(validationFailed: String, conflict: String)` thus gave every CDI
application C201 "no bean has the type String" twice. The stack vetoed the class (`StaleProblemsMapperVeto`).

Now its constructor without parameters, with the problem types' defaults, carries `@Inject`. An application that set
other problem types still registers an instance with the primary constructor, as before.

The other classes the ORM ships were checked against the same problem:

* **Beans:** only `StaleAggregateMapper` and `VersionRequiredMapper` (`@Provider`, no parameters) and
  `TransactionalInterceptor` (`@Interceptor`, taking `CurrentSession`, a bean `OrmExtension` adds) become beans.
* **Not beans:** `OrmUnitOfWork`, `OrmSessionBinder`, `OrmEntityLoader`, `OrmVersionCheck`, `RequestSession`,
  `OrmTransactionServices`, `CdiSaveEvents` and `OrmSharingFacts` carry no bean-defining annotation. The application
  or the extension makes them.

`ProvidersCdiSuite` checks all of this:

* The CDI validator (`Validation.runSelected` at deployment level, as `cdiValidate` runs it) over the three mappers with
  `RestCdiExtension` reports no problem of the ORM's. Without `@Inject` it reports exactly the two C201.
* An inventory of the ORM's classes with a bean-defining annotation is exactly those four.
* Built by a CDI container, the mappers answer 409 (`StaleAggregate`, the mapper's problem `stale`), 428
  (`VersionRequired`) and 400 (any other problem). `Ao14Suite` keeps checking them through HTTP.
