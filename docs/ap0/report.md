# AP0, first part: the Order slice on PostgreSQL 19 (JVM)

8 December 2026. Architecture draft 0.7 records the results (`docs/ARCHITECTURE.md`; E-O16 to E-O18 in section 16).
The owner started AP0 on 8 December 2026 ("postgres 19 läuft"). His decisions are in force: Q-O5 (one direct-style
`Session`), and Q-O12 to Q-O14 (load on access, `@BatchSize` counting owners with a default of 1, `LoadInBatch` on
every platform). The sibling changes XR-O2 (Property) and XR-O3 (JSON Mapper) are not applied. Where AP0 needs the
unloaded state, it prototypes it inside this repository (section 4).

## 1. What was done

| Gate (15) | State | Evidence |
|---|---|---|
| G1 PostgreSQL 19 | **Met.** E-O2, E-O3 and E-O6 repeated with the same results. E-O4 and E-O5 have the same ordering. The assertion of 5.4 is verified (A-O1) | `evidence/*-pg19.txt`, E-O16 |
| G2 Three runtimes | **JVM part met.** pgJDBC on HotSpot covers load, edit, save, no-op save, stale conflict, locking read and rollback. Native image and Node.js (phase 4) are open | `poc-tests` (13 tests) |
| G3 Cost | Open: needs Hibernate 7.4 (owner's question 7 of 2026-12-08) | — |
| G4 Queries and loading on access | **The loading half met on the JVM**, with the stand-in of section 4. Queries (phase 2) are open | `poc-tests` |
| G5 Web integration | Open (phase 4) | — |

### 1.1 The laboratory

PostgreSQL 19.0 runs as the service `postgresql-x64-19` on port 5432. Its credentials are not known here, and its
service and authentication configuration were left alone. PostgreSQL 18 was not touched either.

As in drafts 0.2 and 0.3, the laboratory is a throwaway cluster:

* built from the 19 binaries: `initdb -D target/pg19lab -U postgres -A trust -E UTF8 --locale=C`;
* started with `pg_ctl … -o "-p 54329 -c listen_addresses=127.0.0.1 -c shared_buffers=256MB"`;
* lives under `target/`, which git ignores;
* has two databases: `lab` (01-schema.sql, 100,000 orders) and `orm_ap0` (the suite's own, recreated on every run).

`docs/evidence/` stays unchanged. Its `q.sh` names the 18 tools, so `evidence/lab/q19.sh` is the same wrapper for
the 19 tools. The concurrency scripts ran from a copy that calls it.

### 1.2 The code

| Module | What it holds |
|---|---|
| `api` (JVM, JS) | `Entity`, `Root` (UUID v7 id at construction, `version` -1), `Ref` (empty, id, loaded; `get` loads through the session that read it), `@Table`, `@Column`, `@BatchSize`, `@Generated`, the errors of 4.6 |
| `core` (JVM, JS) | `Mapping` (columns from the types through Property's resolution engine; codecs for text, int4, int8, float8, bool, numeric, uuid, timestamptz, date, Scala 3 enums, `Option`, `Ref`). `Statements` (the texts of 5.1, 5.2 with the masks of 5.3 and the assertion of 5.4, 4.4, 4.5, laboratory DDL). `Session` and `Database` over the connection SPI (10.1) |
| `jdbc` (JVM) | `JdbcSource`: a small pool of long-lived pgJDBC connections, `$n` parameters (F1) |
| `poc-tests` (JVM) | The model of 1.2: `Order` (`@Table("orders")`, `@BatchSize(16)` on `lines`, `@Generated createdAt`), `OrderLine`, `Customer`, `Product` and `Manufacturer` (`@BatchSize(8)` each). `Ap0Suite`, and `printStatements`, which writes `evidence/statements.sql` |

`sbt --server "pocTests/test"` runs 13 tests, all passing, in 0.2 s against the laboratory cluster:

* **mapping:** the columns and their order, `order_line` by `order_id`, `created_at` generated, the snapshot slot not
  a property;
* **insert:** one statement, version 0, the database's `created_at` read back;
* **load on access:** `get` is one statement and leaves the lines unloaded. The first access is one statement, the
  second none, and there is one instance per id;
* **`@BatchSize(16)`:** 20 orders in the session, two statements for all their lines;
* **`Ref.get`:** 10 products in two statements (chunks of 8), their two manufacturers in one, one instance per id;
* **save:** a status change, a changed line, a deleted line, two moved lines and a new line, in **one** statement.
  A second save sends nothing. A fresh session reads the result back;
* **unloaded collections:** a save of the root alone leaves the lines untouched, and a write to unloaded lines is
  refused;
* **stale writer:** `StaleAggregate`, the first writer's note stays;
* **stale between load steps:** the root changed before the collection loaded: `StaleAggregate`;
* **assertion:** another writer deletes a line without the root. The save then fails as `AggregateDamaged`
  (SQLSTATE 22004 as cause), and version and status in the database are unchanged;
* **`LoadInBatch`** inside `Property.batch`; **`NotLoaded`** for a collection and a reference after `close`;
* **delete:** cascades to the lines. Deleting a referenced product is `StillReferenced`;
* **transaction:** a locking load; a rollback puts the version and the snapshot back, and the next save in a
  transaction commits.

`core` links for Scala.js (`coreJS/compile`). Nothing runs there yet: the executor over node-postgres is phase 4.

## 2. A-O1: `error_on_null` (E-O16, `evidence/E-O16-assertion-pg19.txt`, `evidence/lab/07-assertion.sql`)

* `error_on_null(x)` returns `x`. For NULL it raises **SQLSTATE 22004** (`null_value_not_allowed`), "null value not
  allowed".
* The save statement ends with `case when no guard row then NULL (stale) else error_on_null(case when every child
  count equals its array's length then the answer end) end`. A child id of another order in the delete list therefore
  undoes the whole statement, guard included: version and status stay as they were. On 18 it committed the version
  bump (E-O2, T3b).
* A stale version still answers NULL without an error, so `StaleAggregate` and `AggregateDamaged` stay apart.
* `saveAll` with one stale version of two: error, neither written. With both right: both written. All-or-nothing
  needs no lock and no gate (5.4's 18 form).
* 22004 is a generic code. The session maps it to `AggregateDamaged` only for its own save statements, where nothing
  else can raise it (F5).

## 3. G1: the earlier experiments on 19

| Experiment | Result on 19.0 |
|---|---|
| E-O2 write semantics (`E-O2-write-semantics-pg19.txt`) | Identical to 18.6 apart from timestamps, ids and the `DETAIL` lines 19 adds to two errors |
| E-O3 concurrency and locking read | Identical. At READ COMMITTED the second writer waits, then finds the guard empty; at REPEATABLE READ it fails to serialise. A locking read in one statement still returns version 1 with the eight lines of version 0. 4.5's two statements stay |
| E-O6 masks, TOAST, HOT | Identical: 55 kB against 41 MB of WAL; the stored value is reused; a NULL under the mask sets NULL. Heap-only updates: 200 of 200, 400 of 400, then 400 of 600 when the indexed value changes. Section D of `05-masked-update.sql` counts a table its earlier steps also updated, on 18 as on 19; 06 is the measurement |
| E-O4 read shapes (`E-O4-read-shapes-pg19.txt`), pinned load run | read-B 0.84 ms (1 client), 9,017 tps (8); read-N 1.10 ms, 6,167 tps. Same order as on 18 |
| E-O5 write cost (`E-O5-write-bench-pg19.txt`), pinned load run | One statement 280 µs against five plus `COMMIT` 364 µs (sync); 194 against 415 µs (async). Eight connections: 13,308 against 9,994 saves/s. The pipelined form is fastest again. The consistency check is clean |

The load runs are E-O4 and E-O5. They ran under `LOADRUN.lock`, announced to the coordinator, with the client
pinned to the P-cores. The server's processes were not pinned. Absolute figures are not comparable with the 18 run
of 3 December: another day and other pinning. Only the order within one run is claimed.

## 4. The stand-in for XR-O2

Property's `ListProperty` is final and has no "not loaded" state, so a plain read of `order.lines` cannot load.
The ORM therefore keeps the state beside the holder:

* An unloaded holder is **empty**. Access loads it through `Session.load(order, _.lines)` (4.2, Q-O13) or through
  `order.lines.loaded`, an extension in the session's scope. It runs the chunked load step, then returns the holder.
* A **write** to an unloaded holder is noticed through `onInvalidate` and refused at the next load or save
  (`NotLoaded`). Merging it with the rows would guess.
* **Hydration** fills the holder with `setAll`. That delivers an event to the holder's listeners; with XR-O2 it would
  deliver none (Property 14.2).
* `LoadInBatch` reads Property's `internal.Context` (`batchDepth`, `delivering`). That is public, but internal. XR-O2
  asks Property for a supported query of this (F3).

With XR-O2, `order.lines.size` would load by itself, and `.loaded` would disappear. Everything else is built as 4.2
says: the chunk with the accessed owner first, the root version on every step, `StaleAggregate`, `NotLoaded`, and
`save` leaving unloaded collections alone.

## 5. Findings

| Id | Finding | Consequence |
|---|---|---|
| F1 | pgJDBC takes `?` placeholders, not `$n`, and reads the `?` of `jsonb` as one. The core writes PostgreSQL's `$n`, the form node-postgres takes. `JdbcSource.translate` rewrites `$n` to `?`, binds each occurrence, escapes `?` as `??` and skips literals and quoted identifiers | One statement text for both drivers (10.3); the translation is cached per text |
| F2 | The ORM's unloaded state lives beside the holder (section 4) | XR-O2 stays the way to 4.2's "first access loads". Until it is decided, applications call `.loaded` or `Session.load` |
| F3 | `LoadInBatch` needs to know whether a batch or a delivery is running. Property only answers this through `internal.Context` | Part of XR-O2: a public `Property.isBatching` or similar |
| F4 | Reflection's plugin listed `Ref` among the classes it does not describe (R122). Mapping needs only `Ref`'s type symbol, so AP0 does not care | 3.2 promises metadata for `Ref` (for paths through `get`, A-P11); phase 2 checks it with the query DSL |
| F5 | `error_on_null` raises the generic 22004 | Mapped to `AggregateDamaged` only for the session's own save statements |
| F6 | E-O3's anomaly is unchanged on 19 | The locking load stays two statements (4.5) |
| F7 | Version 1 of the identifiers draws its random bits from `scala.util.Random` | Phase 1: `SecureRandom` on the JVM, `crypto.getRandomValues` on Node.js |

## 6. What AP0 leaves for phase 1 and later

**Phase 1 (on the JVM):**

* owned entities with collections of their own (AP0 allows one level, the Order slice);
* value arrays, `jsonb`, `@Embedded`;
* sets and maps of entities;
* `saveAll` in Scala (its SQL is verified, E-O16);
* validation before a save (8.3);
* the masks' `plan_cache_mode` question (5.5 point 3);
* `refresh`, `retrying` and `readOnly`.

**Later phases:**

* phase 2: queries;
* phase 3: schema and the plugin;
* phase 4: native image, Node.js, CDI, mapper and servlet integration;
* phase 5: tenant, locale, inheritance;
* G3, which needs Hibernate 7.4 in the Coursier cache, for the owner to decide.

## 7. Running it again

```bash
# the cluster (once); PostgreSQL 19's binaries
initdb -D target/pg19lab -U postgres -A trust -E UTF8 --locale=C
pg_ctl -D target/pg19lab -l target/pg19lab.log -o "-p 54329 -c listen_addresses=127.0.0.1 -c shared_buffers=256MB" -w start
bash docs/ap0/evidence/lab/q19.sh createdb lab
bash docs/ap0/evidence/lab/q19.sh psql -X -q -d lab -f docs/evidence/lab/01-schema.sql
bash docs/ap0/evidence/lab/q19.sh psql -X -q -d lab -f docs/ap0/evidence/lab/07-assertion.sql   # E-O16
```

```powershell
sbt --server "pocTests/test"                                         # the suite; creates orm_ap0
sbt --server "pocTests/runMain com.anjunar.scalaee.orm.poc.printStatements"
```
