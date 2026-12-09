# WP16: a lazy load after another writer's save (A-O9, D-S4)

Done 2026-12-09, draft 0.58.

A load step answers each owner's current root version (4.2). Before, a difference was `StaleAggregate` in every
session, so a GET whose aggregate another request saved between the root's load and a collection's access failed. As
decided in D-S4:

* **A read-only session** (`db.readOnlySession`, `openSession(readOnly = true)`, the unit of work's `Read` mode) takes
  the rows as they are now and raises nothing: it can save nothing, so it cannot write a mix of two states. An owner
  deleted meanwhile gets an empty collection. The root's columns stay as they were loaded; a reader that needs one
  state uses `ConsistentRead` (one snapshot, where this cannot happen).
* **A session that may write** keeps `StaleAggregate`.

Both loaders follow it: owned collections (`loadCollection`, the chunk's other owners too) and many-to-many members
(`loadLinks`).

Tests: `Phase1Suite` "D-S4 (WP16)" (a line removed by another writer, the shipment's parcels below, an order deleted
meanwhile), `Wp11Suite` (links after another writer's save of the root); the writing session's `StaleAggregate` stays
covered by "StaleAggregate on a deeper load step" and `Wp11Suite`.