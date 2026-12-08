# WP21: a client's stale version (F-OV1)

Draft 0.40, 2026-12-08. Raised by the JSON mapper's thread through the coordinator: a version property is not a lock
by itself.

## The gap (confirmed)

Where the view leaves `version` out (as `View[Order](_.note)` does), the mapper treats a document's `version` as not
accepted: under lenient rules it only gets a note, and the change goes through. (Where no view narrows it and access
is `permitAll`, the mapper plans and applies `version` itself, and the save's guard then refuses it: the audit
thread's runs of 2026-12-08, `_stack/lab/entity-as-parameter`. The fix holds either way.) The ORM's save checks the root's version in memory against the row (`StaleAggregate`), but a root loaded
in the same request holds the current version. So a client that read version *n*, while another writer saved *n + 1*,
overwrote that writer's change without any error. `Wp21Suite` shows it first, with the mapper alone, on PostgreSQL and
SQLite.

## The fix (in the ORM, not the mapper)

`scala-ee-orm-json-mapper`, `OrmJson`:

* `checkVersion(document, target, check = VersionCheck.IfPresent, key = "version")` compares the document's version (a
  JSON number, or a string where the mapper writes longs as strings) with the loaded root's, before anything is planned
  or written: a different one is `StaleAggregate` (`expected` is the client's version, the message names both).
* `prepare(mapper, document, target, view, check, options)` and `prepare(mapper, patch, target, check)`: the mapper's
  `prepare` after `checkVersion`. This is the ORM's way to change a loaded root from a client's document.
* `VersionCheck`:
  * `IfPresent` (the default): a version in the document must match; a document without one is applied as in 1.0 (the
    save's check against the database is all there is), documented.
  * `Required`: a document without a version, or with one that is not a number, is the new `VersionRequired` (api).
  * `Off`: 1.0's behaviour.
* A new root (version -1) is not checked. Only roots carry versions (owned entities have none), so only the document's
  top-level key is compared.

Decisions taken here (ordinary design): the check lives in `OrmJson` because the mapper offers no hook that sees the
document's version (it is read-only, so `ObjectValidator` never sees it as a change); the mapper stays unchanged. A
caller that used `mapper.prepare` directly kept 1.0's behaviour (until the mapper's hook, below).

`scala-ee-orm-rs`: `StaleAggregateMapper` (409, the message as text) and `VersionRequiredMapper` (428), to register
with the application's providers. A stale save or commit (another writer between load and save) maps to 409 the same
way.

## Verification

`Wp21Suite`, 3 cases:

| Case | Shows |
|---|---|
| PostgreSQL | the gap with the mapper alone; `OrmJson.prepare` with the stale version: `StaleAggregate`, nothing applied; a stale patch likewise; the current version saves; no version under `IfPresent` passes, under `Required` is `VersionRequired`; `"x"` is `VersionRequired`; a long as a string passes; `Off` passes a stale one; a new root is not checked |
| SQLite | the same scenario over sqlite-jdbc |
| REST | `PUT /wp21/orders/{id}` through `OrmUnitOfWork`: a stale document 409 with the message, a missing required version 428, the current one 200 and saved |

Run of the commit: `pocTests/testFull` 33 suites green (171 passed lines with the pilots), both pilots green, `apiCheck` PASS (`VersionRequired` and the `OrmJson` members are additions), `conformanceCheck` PASS.

## Since draft 0.41: the mapper's version hook

The JSON mapper built the hook this report found missing (json-mapper a6f467d, `Builder.version`), and
`OrmJson.configure` registers it for every root. So a direct `mapper.prepare` with another version is refused too
(problem `stale`, under every input rule), and a version is never written from a document: **direct `mapper.prepare`
is safe once the mapper was built through `OrmJson.configure`**. `OrmJson.prepare` stays the ORM's way, for `Required`
(a missing version, 428, which the hook does not check) and for `StaleAggregate` instead of a mapping problem;
`OrmJson.refuseStale` turns the problem into `StaleAggregate`; in REST, `StaleProblemsMapper` (`scala-ee-orm-rs-json`,
`docs/ao14/report.md`) answers it with 409. `Off` now turns off only the ORM's check; 1.0's behaviour is
`OrmJson.configure(builder, versions = false)`. `Wp21Suite` shows the hooked direct `prepare` refused on PostgreSQL and
SQLite.
