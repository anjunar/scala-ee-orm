# Property Policy PP4 on the ORM

**8 December 2026 · ORM draft 0.15 · Property Policy draft 0.7 (`../scala-ee-property/docs/policy/ARCHITECTURE.md`)**

Property Policy's phase PP4 asks the ORM for what its request XR-PP2 lists (policy 11.3): a store for sharings and its
loader, the operator that turns a policy's condition into a predicate and a masked expression of a query, owner paths
through `Ref` without a load or a join, a `ReferenceSupport` for `Ref` (policy 5.8), the removal of a deleted principal,
and the policy's conformance kit passed against PostgreSQL. This report records what was built in the module
`scala-ee-orm-policy` and what the kit and the suite show. Evidence: E-O31 (`evidence/E-O31-pp4-tests.txt`, and `evidence/E-O31-pp4-tests-2.txt` after A-PP3's test).

The property core was not changed. The policy module of Property was used as published locally
(`scala-ee-property-policy` and its testkit, 1.0.0-SNAPSHOT).

## 1. What was built

`scala-ee-orm-policy` (JVM and Scala.js), three files:

* **`PolicySharings`**, the store. A root `SharingRow` in the table `policy_sharing`: the owner (indexed), the setting's
  name, `everyone`, and the principals as a `uuid[]`. The row's id is derived from owner and setting (a version 3 UUID,
  as `UUID.nameUUIDFromBytes`), so that one sharing per owner and setting is a primary key, not a constraint the ORM
  would have to grow. `loader` is the policy's `FactLoader[SharingKey[UUID], Sharing[UUID]]`: one statement for all the
  questions of a `prepare` (policy B-PP3). `share` replaces, `unshare` removes, `removePrincipal` takes a deleted
  principal out of every sharing that names it, `removeOwner` removes a deleted owner's sharings.
* **`PolicyConditions`**, the operator (policy 9.2 to 9.4). `pred(condition)` gives a `Pred` for `query.withPred`,
  `where(query, condition)` the restricted query, `masked(...)` an expression that is the value where the condition holds
  and NULL elsewhere, for ordering and projections (9.3 point 2). Every node is two-valued SQL, never unknown: `OwnerIs`
  is `coalesce(owner = $p, false)`; `Shared` is an `exists` over the store for a sharing for everyone or naming the
  viewer and, for a public setting, a `not exists` for none stored, with the row's owner present; `And`, `Or`, `Not` and
  the constants as they are. An `Opaque` part is refused with the policy's section: a consumer passes the exact
  condition or its `strict` form (9.2).
* **`OrmReferences`**, the `ReferenceSupport` for `Ref`: `get` is the dereferencing step; the target is answered only
  when the reference holds it, so that a decision never loads.

Owner paths are resolved over the ORM's mapping of the query's root by member names:

| Path | SQL |
|---|---|
| a column (`m.id`, `note.authorId`) | the column |
| `ref.get.id` or `ref.id` | the foreign key, no join (policy 5.8) |
| `ref.get.more` | a scalar subquery on the target's table |
| through an eager owned to-one entity, also inside `Option` | a scalar subquery on the element table |
| through `@Embedded` members | the flattened column |

## 2. Results

| | Result |
|---|---|
| A-PP7 (policy): `Shared` has one translation with one meaning in the ORM's SQL | **Met.** The kit passes: 30 generated worlds, 3780 conditions (3540 exact, 240 strict), 14877 decisions compared with the rows PostgreSQL 19 returns |
| A-PP9 (policy): reading the owner on entering an object triggers no load | **Met** for `Ref`: a group whose owner path is `leader.get.id` is decided with no statement and its leader stays unloaded; the owner condition compiles to the foreign key with no join |
| The store answers a `prepare` in one statement | **Met**, by `statementCount` |
| A search by what the caller may read | An anonymous caller's condition for `nickName` (managed, public) finds exactly the members with no sharing or a sharing for everyone, as one query |
| A-PP3 (policy): a request-scoped `PolicySession` behind CDI's client proxy | **Failed, then met.** With the policy as first published, Reflection registered no proxy for `PolicySession` (no descriptor) and CDI refused the deployment; the policy now describes its two traits (its PP5). `PolicyCdiSuite` reaches a session through the proxy, default arguments and a generic method included (policy E-PP10) |
| The rest | `pocTests` 69 tests (65 before; `PolicyCdiSuite` added after the commit of PP4), `pilotGallery` 3, the conformance program on HotSpot, WebAssembly and in a native image equal to its golden file |

## 3. Findings

* **P4-F1. `Ref.id` is a `val`.** The policy refuses an owner path through a `def`, which computes its value rather than
  reading a stored one (policy 5.8). `Ref.id` was declared as `def` in the trait and implemented as a field or a
  computation in its cases; it is now a `val` in the trait and in all three cases. The API is unchanged for callers.
* **P4-F2. Rules on `Root` or `Entity` require deciding every subclass in the registry.** A section `rules[Root]` that
  grants `id` and `version` applies to every described subclass, and the policy's completeness check then asks for every
  property of all of them, the ORM's test models included (74 in this build). A consumer writes such grants per class,
  or a generic helper, as the application is advised to do for `AbstractEntity` (policy 11.6, F6).
* **P4-F3. The store is not tenant-scoped.** Owners are UUIDs and unique across tenants, so a sharing belongs to its
  owner wherever he is. A tenant-scoped store would add the tenant to every `exists` and gain nothing.
* **P4-F4. A portable MD5.** Scala.js has no `MessageDigest`; the module carries MD5 written out (its constants as
  literals, not computed from `sin`), checked against `UUID.nameUUIDFromBytes` for names of every padding length.
* **P4-F5. B-PP5 is not measured here.** The mapper's `write` through the bridge against `permitAll` is its J5b's
  measurement (policy 15.2); the ORM adds nothing to a decision in memory.
* **P4-F6. Not built:** sharings loaded with a graph (optional in XR-PP2), and the automatic conditions of policy Q-PP4's
  second choice: a query adds a condition only when the caller passes one. A resolver adapter that answers `Existing`
  for a type inheriting its owner where the object is held (recommended, F10) is not built either; it belongs with the
  mapper's bridge and the application's resolver.

## 4. Open

Nothing for 1.0 on the ORM's side. The policy's PP5 sets its budgets and records this phase in its own document.

## 5. 1.1: on `scala-ee-property-policy-cdi`

Draft 0.51, 8 December 2026, the coordinator's switch. The policy's own CDI module (A-P3, Q-PP9; Property 97dc159)
replaces what `poc-tests` wrote for A-PP3: `PolicyBeans.scala` is gone. The module brings the request's
`PolicyCaller`, set once by the authentication, and the request-scoped `PolicySession`. It makes the session from the
application's one `Policy` bean and binds every `PolicyFacts` bean.

The ORM's part is `OrmSharingFacts(fact, session)` in `scala-ee-orm-policy`. It is the store's loader
(`PolicySharings.loader`) as a `PolicyFacts`, reading through the session `session()` answers when the policy loads.
The application declares the bean:

```scala
@reflect @Singleton class Sharings(current: CurrentSession) extends OrmSharingFacts(Access.sharing, () => current.get)
```

Decisions (mine, recorded):
* **No ready-made bean.** The policy compares facts by identity, and the fact `sharing` belongs to the application's
  vocabulary (`PolicyDsl.sharing`). The ORM cannot name it, so it gives a class to extend, not a bean.
* **In `scala-ee-orm-policy`, not in `scala-ee-orm-cdi`.** The class needs only the `PolicyFacts` trait. As a result,
  `orm-policy` depends on `scala-ee-property-policy-cdi`, which brings the policy and CDI's api, no CDI runtime. Putting
  it in `orm-cdi` instead would make every CDI application of the ORM depend on the policy.
* **The ORM session is a function.** It is read at load time, so a singleton bean serves each request with its own
  session (`CurrentSession`, the request's unit of work).

`PolicyCdiSuite` (3) covers:
* A-PP3 through the module's beans (the client proxy, the defaults and the generic methods, a condition as a query);
* a sharing that the store changes, as the next request's session sees it: public, then shared with nobody, then shared
  with one member;
* without the ORM's bean, the policy's own failure: "no loader for the fact sharing".
