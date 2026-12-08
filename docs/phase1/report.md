# Phase 1 on the JVM: report

**8 December 2026 · architecture draft 0.8 · PostgreSQL 19.0, pgJDBC 42.7.13, JDK 25, Scala 3.9.0**

Phase 1 of the roadmap (`ARCHITECTURE.md` 15) is the mapping model, load, save, delete, sessions, transactions and
errors on the JVM. AP0 built the Order slice one level deep (`docs/ap0/report.md`); its section 6 listed what phase 1
had to add. This report says what was built, what the tests show, what was measured, and what is left.

## 1. What was built

| Item (AP0 report 6) | Where | Sections |
|---|---|---|
| Owned entities that own entities, at any fixed depth | `core/Mapping.scala` (`EntityMapping.tree`, `parent`, `rootMapping`), `core/Statements.scala`, `Session.scala` (`diffBelow`, `insertBelow`, `fill`) | 3.1 rule 4 |
| Owned entities in a `SetProperty` (no `position`) and an owned to-one entity in a `Property[Option[E]]`, read with its owner | `Holding.List`, `Holding.Set`, `Holding.One` | 3.1, 4.2 |
| Value arrays (`ListProperty[V]`, `SetProperty[V]` → `V[]`, sets sorted) and `MapProperty[String, V]` → `jsonb` | `Codec.ArrayOf`, `Codec.JsonbMap` | 3.4 |
| `@Embedded`: a plain `val` of a `@reflect` class with properties, its columns prefixed `<member>_` | `ColumnMapping.via`, `EntityMapping.members` | 3.4 |
| `saveAll`: roots of one type, new ones in one statement, changed ones in another, all or nothing; a transaction around both | `Session.saveAll` | 4.3, 5.4 |
| Validation before any SQL | `spi/Validator.scala`, `Database(validator = …)` | 8.3 |
| `refresh`, `retrying(n)`, `readOnly` sessions | `Session.refresh`, `Session.retrying`, `Database.readOnlySession` | 4.1, 4.2, 4.5 |
| Identifiers from a cryptographic source (AP0's F7) | `RandomBits`: `SecureRandom` on the JVM, `crypto.getRandomValues` on Scala.js | 3.3 |
| The masks' `plan_cache_mode` question | `JdbcSource`: `force_generic_plan` by default (E-O19) | 5.5 point 3 |

The test model (`poc-tests/…/Model.scala`) is AP0's slice plus depth: `OrderLine.discounts`, a `SetProperty[Discount]`
with `@BatchSize(32)`; `Order.shipment`, a `Property[Option[Shipment]]` whose `Shipment` owns a `ListProperty[Parcel]`;
`Product.tags` (`text[]`) and `Product.attributes` (`jsonb`); `Customer.phones` (`text[]`) and `@Embedded
Customer.address`. The aggregate Order is now four owned tables on two levels: `order_line`, `discount`, `shipment`,
`parcel`.

### 1.1 How a deeper save stays one statement

The write statements take the roots as `$1` and, per collection of the aggregate's tree (depth first), the deleted,
updated and inserted rows (`docs/phase1/evidence/statements.sql`). Every child row names its owner (`__owner`), and a
child statement accepts a row only if its owner lies inside the guarded aggregates:

* existing owners: the owner table joined up to `guard` (`existingOwners`), for deletes and updates;
* new owners: those the same statement inserts (`i_k` returns their ids), unioned in for inserts.

The final check compares every child statement's row count with the length of its array, as AP0 did; a forged id or
owner changes a count and `error_on_null` undoes everything (5.4). A load step for a deeper collection joins the
owner up to the root, so that each owner's current root version comes back with its elements (4.2).

## 2. Tests

30 tests against 19.0 in two suites, all passing (`sbt --server "pocTests/testFull"`): AP0's 13, 5 for the first
phase-1 items (`Ap0Suite`), 12 for depth and the rest (`Phase1Suite`). They show:

* an aggregate of three levels with a set and a to-one entity is inserted by one statement, and saved again by none;
* `get` reads the to-one entity with its owner (one statement); its parcels, the lines and the lines' discounts load
  on access, the discounts of all three lines in one chunk (`@BatchSize(32)`);
* changes at every level (a discount deleted, one updated, one inserted under another line, a line removed with its
  loaded discounts, a parcel added, the carrier changed) are one statement; a second save sends nothing;
* the to-one entity set to `None` is deleted with its parcels; a new one is inserted; one replaced in a single save
  works (its `unique (order_id)` is deferrable, checked at the statement's end);
* an unloaded deeper collection is not part of the diff, and a write to one is refused (`NotLoaded`);
* the assertion below the first level: a discount deleted behind the version's back makes the save `AggregateDamaged`,
  and the root's change is undone with it;
* a deeper load step after the root changed fails with `StaleAggregate`;
* moving a line between two orders, and putting one line twice into a new order, are refused before SQL (3.1 rule 2);
* `saveAll` of three new orders is one statement, of three changed orders one more; with one root stale it writes
  nothing and names that root;
* arrays and `jsonb` round-trip, and their masks leave a column changed by another writer alone; so does `@Embedded`;
* `refresh` overwrites local edits and unloads collections; `retrying(3)` runs a block again after a stale save;
* a read-only session loads on access and refuses `save`; a validator's violation is thrown before any statement;
* `Uuid7` gives version 7, the RFC variant, ascending ids within one millisecond.

## 3. Findings

| Id | Finding | Consequence |
|---|---|---|
| P1-F1 | AP0's child statements matched rows to *some* root of the statement (`c.order_id = g.id`); with `saveAll` a forged child id of another root of the same call would have passed | Every child row names its owner and the statement checks it against the owners inside the guard (1.1) |
| P1-F2 | The parts of one statement see the snapshot before it (5.6): a removed line's discounts must not be listed as deleted, or a row would be changed twice | The diff does not descend into a removed element; `ON DELETE CASCADE` removes what it owns |
| P1-F3 | An element that already has a snapshot but is new to its collection was read or written under another owner | Refused as a move (3.1 rule 2), also across two saves; a move is a delete and an insert with a new id |
| P1-F4 | An owned entity's insert does not return values | `@Generated` is allowed on roots only (a mapping error elsewhere) |
| P1-F5 | A map of owned entities has no column design in the architecture (3.1 names lists, sets and to-one entities) | Refused with a mapping error; a list or set of them is the form |
| P1-F6 | 4.3 says `save` returns the changes it wrote; phase 1 returns whether a statement ran (`save`) or how many roots were written (`saveAll`) | The change list belongs with events and the mapper (phase 4); open until then |
| P1-F7 | The owned to-one's uniqueness must be deferrable like the list positions, or a replacement in one save can collide | `unique (owner) deferrable initially immediate` |
| P1-F8 | Scala.js needs no `scalajs-java-securerandom` for `Uuid7`: `RandomBits` calls `crypto.getRandomValues` itself. An application entity that calls `UUID.randomUUID()` does need that library (the JSON mapper's F-J7-5) | Note for the guide of phase 4 |
| P1-F9 | `@Embedded` needs `@reflect` on the embedded class: `Entity`'s inherited `@reflect` does not reach it | Stated on the annotation; the mapping error names it |

## 4. What was measured: `plan_cache_mode` (E-O19)

5.5 point 3 left open whether the ORM sets `plan_cache_mode = force_generic_plan` for its statements. Measured on the
phase-1 aggregate (`PlanCacheBench`, `docs/phase1/evidence/E-O19-plan-cache-pg19.txt`), one unit of work being `get`,
three load steps and one save that changes three levels; 300 rounds, each opening a fresh connection per mode (A/B
alternating) and running 10 units; then 3,000 units on one connection per mode. Pinned to the P-cores under
LOADRUN.lock; another session's build used about 2.6 cores meanwhile, which hits both modes alike.

| Executions on a connection | Save, `auto` | Save, generic | Unit, `auto` | Unit, generic |
|---|---|---|---|---|
| 1 (connection set-up dominates) | 3.84 ms | 3.86 ms | 50.3 ms | 52.8 ms |
| 2 to 6 | 2.15–2.28 ms | 0.78–0.91 ms | 3.0–3.2 ms | 1.24–1.52 ms |
| 7 to 10 | 0.81–0.83 ms | 0.80–0.81 ms | 1.55–1.62 ms | 1.27–1.28 ms |
| Steady, mean (p99) | 0.567 (1.06) ms | 0.516 (0.77) ms | 1.29 (2.21) ms | 0.91 (1.33) ms |

Read: with `auto` PostgreSQL plans the first executions of each statement on a connection one by one; for the save of
a two-level aggregate (13 data-modifying parts) that costs about 1.4 ms each time, and the generic plan is as fast as
the custom one afterwards. The load steps keep a cost under `auto` even in the steady state (a unit 0.91 against
1.29 ms). **Decision taken in phase 1:** `JdbcSource` opens its connections with `plan_cache_mode =
force_generic_plan`; an `options` property of the caller replaces it. A statement whose generic plan is bad would
show up in phase 2's query shapes; the ORM's own statements are all key-driven.

## 5. What is left

* **Phase 2:** queries, projections, bulk statements, keyset paging; F4 of AP0 (`Ref`'s Reflection metadata) with the
  query DSL.
* **Phase 3:** the schema module, `ormValidate`, `ormVerify`, the sbt plugin; the laboratory DDL of
  `Statements.ddl` is its starting point.
* **Phase 4:** Node.js (WebAssembly with JSPI) and the native image, CDI, Validation (the `Validator` SPI is where it
  plugs in), servlet and mapper integrations; `save`'s change list (P1-F6). Node.js needs node-postgres (`pg`), not
  installed.
* **Phase 5:** tenant, locale, inheritance, the pilot.
* **XR-O2:** the stand-in is unchanged and now serves every level (`holder.loaded` for lists and sets,
  `Session.load` for any `Observable` holder of an owned collection).
* **G3** waits for the owner's answer on Hibernate 7.4 in the Coursier cache.

## 6. Running it again

```powershell
pg_ctl -D target/pg19lab -l target/pg19lab.log -o "-p 54329 -c listen_addresses=127.0.0.1 -c shared_buffers=256MB" -w start
sbt --server "pocTests/testFull"
sbt --server "pocTests/runMain com.anjunar.scalaee.orm.poc.printStatements"                      # statements.sql
sbt --server "pocTests/runMain com.anjunar.scalaee.orm.poc.planCacheBench 300 10 3000 1000"      # E-O19, under the lock
```

The benchmark's JVM is forked (`run / fork`); pin it with `(Get-Process -Id <pid>).ProcessorAffinity = 0xFFFF` as it
starts, as E-O19 was.
