# F-C4-11: `insert`, `detach`, `clear` (1.1, draft 0.67)

Found by the stack's audio upload: up to 50 MiB written as 256-KiB chunks in one transaction (a rejection must roll back
completely). A session kept every saved root and its snapshot until it closed, with no way to let go of one, so the
request held every chunk. Hibernate's way was persist, flush, detach per chunk. Decided by recommendation: both of the
following, for different cases.

## `session.insert(root)`

Writes a new aggregate as `save` does: validation, `BeforeSave`, `@Owner`, `@Generated` values and the version set on
the instance, inside the current transaction if there is one. It keeps nothing of it: the root does not enter the
identity map and takes no snapshot, and nothing is recorded to put back on rollback. Afterwards the instance is
**detached**:

* `save`, `delete` and `pendingChanges` refuse it;
* a `get` or `find` of its id loads a new instance;
* a collection it had not loaded is `NotLoaded` (a new root's are loaded).

A root that was read or saved is refused (`IllegalArgumentException`): `save` writes its changes. Save observers still
hear of the insert; inside a transaction they hold the changes until it ends, as for `save`.

## `session.detach(root, discard = false)` and `session.clear(discard = false)`

`detach` lets go of a root this session holds (read or saved). It leaves the identity map, its snapshot and those of
its loaded owned entities are dropped, and so are its translation editor and the entities kept for batch loading. A
root with changes no `save` wrote (members, owned collections, translation edits) is refused with the list of
changes, unless `discard = true`: then they are dropped, never written (no silent loss as in Hibernate). Afterwards the
instance is detached, as after `insert`. Detaching a detached root does nothing; a root this session does not hold is
an `IllegalArgumentException`.

`clear` is `detach` for every root the session holds and every entity it read: the identity map and the references
read are emptied. While any root has unsaved changes it refuses, changes nothing and names them all, unless
`discard = true`.

Loaded `Deferred` values belong to the entity, not the session: once the session lets go of the entity, they go with
it.

## Rollback

* **After `insert`:** the row is gone and the session is as it was. It never held the root, and the instance stays
  detached; a retry makes new instances (as `transaction`'s retry does).
* **After `detach` or `clear` in a transaction:** a detached instance stays detached. Its version is put back, as the
  database's is; the session holds no instance of it, so the next `get` reads the database's state.
* **Memory:** what a `save` in the same transaction recorded to put back on rollback is kept until the transaction
  ends. For a bulk write in one transaction, `insert` keeps memory flat; `save` then `detach` does not.

## Tests

`FC411Suite` runs on PostgreSQL and SQLite.

**Chunks.** 200 inserts of 256 KiB in one transaction. At its end the session holds about 1 MiB more than before,
which is the five chunks the test itself keeps; the same upload with `save` holds about 50 MiB. Also checked:

* a rejected upload leaves no row;
* `save` and `delete` refuse an inserted instance;
* a `get` loads a new instance with the stored values;
* `insert` refuses a root that was read;
* the session works on after a rollback in it.

**Detach.**

* without changes: a get afterwards loads a new instance, an unloaded collection is `NotLoaded`, a save is refused;
* with a changed member or a changed owned element: refused, still held, then dropped with `discard`;
* `clear` refused naming the root, then with `discard`;
* a rollback after `save` and `detach` in one transaction: the version is put back, the database is unchanged, the
  instance stays detached, a fresh instance saves.