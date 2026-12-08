# G3, cost against Hibernate and hand-written JDBC: report

**8 December 2026 · architecture draft 0.11 · PostgreSQL 19.0 (the laboratory, loopback), pgJDBC 42.7.13,
Hibernate 7.4.11.Final, JDK 25, Scala 3.9.0**

Gate G3 (`ARCHITECTURE.md` 15) compares a page of 50 aggregates and a save with Hibernate 7.4 and hand-written JDBC,
recording p50, p99, round trips and allocations. This report gives the bench, the changes it led to (G3-F1, G3-F2),
the results and what G3 still lacks.

## 1. The bench

`g3-bench/` (not aggregated, not published; Hibernate from the local Coursier cache, the owner's decision 7, 14.2):

* **Data:** 5,000 orders of 100 customers in `orm_g3`, each with a shipment, 1 to 5 lines and 0 to 2 discounts per
  line. One schema, the ORM's (`Schema.derive`); Hibernate's entities (`HOrder`, `HOrderLine`, `HDiscount`,
  `HShipment`, `HCustomer`, `HProduct`) are mapped onto the same tables.
* **(P) a page:** 50 orders by creation time with their shipment, lines and discounts, every element touched. The ORM
  and Hibernate load on access with `@BatchSize` 16 for the lines and 32 for the discounts on both sides; JDBC reads
  the same with typed statements per level.
* **(S) a save:** one order with its lines; change a line and the note, add a line with a discount or remove the last
  one, save. Hibernate: a pool of 2, `jdbc.batch_size` 16, ordered inserts and updates.
* 21 rounds of 50 operations each, the first discarded; p50 and p99 over the rest; statements counted per operation
  (Hibernate through a `StatementInspector`); allocation from the thread's allocated bytes.
* A statement-shape microbench: one load step of `Order.lines` for 16 owners in four shapes, 3,000 executions each.

## 2. What it found, and what changed

* **G3-F1, flat load steps.** The load step built one nested `json_agg` per owner. One JSON row per element (owner id,
  root version, element row, or null for an owner without elements) costs the server less: 83 against 109 µs per
  step on a quiet machine (E-O23). Load steps return flat rows now, grouped by owner in the session (`Statements`,
  `Session.loadCollection`).
* **G3-F2, no UUID draw during hydration.** Every entity constructor drew a UUID v7 from `SecureRandom` for its id,
  which hydration then overwrote. `Uuid7.whileFilling` hands hydration a placeholder; `RandomBits` on the JVM buffers
  4 KiB per `SecureRandom` call. ORM page p50 1,898 against Hibernate's 1,486 µs after this change alone.
* **Statement waiting.** `Session.statementNanos` measures the time spent leasing, waiting for the round trip and
  reading the text rows: 66 to 71 % of the ORM's page time and 79 to 88 % of its save time.

## 3. Results

The final runs (E-O27) were taken under `LOADRUN.lock`, pinned to the P-cores, but **not on a quiet machine**: another
session's JVM used about 2.6 cores, and absolute times vary by a factor of 1.7 between the three runs. Ratios within a
run hold better. The quiet run before G3-F1 and G3-F2 (E-O23) is the reference for absolute times.

| | ORM p50 / p99 µs | Hibernate p50 / p99 µs | JDBC p50 µs | ORM / Hibernate p50 |
|---|---|---|---|---|
| (P) quiet, before F1, F2 (E-O23) | 2,063 / 4,007 | 1,487 / 4,543 | 735 | 1.39 |
| (P) run 1 (E-O27) | 2,685 / 5,121 | 2,540 / 4,767 | 1,074 | 1.06 |
| (P) run 2 | 2,099 / 4,155 | 1,772 / 4,712 | 817 | 1.18 |
| (P) run 3 | 3,608 / 6,831 | 3,064 / 7,325 | 1,259 | 1.18 |
| (S) quiet, before F1, F2 (E-O23) | 934 / 1,516 | 701 / 2,196 | 279 | 1.33 |
| (S) run 1 | 1,349 / 2,708 | 1,484 / 3,678 | 484 | 0.91 |
| (S) run 2 | 1,165 / 2,389 | 854 / 3,283 | 340 | 1.36 |
| (S) run 3 | 2,144 / 4,264 | 1,684 / 5,726 | 531 | 1.27 |

| Per operation | ORM | Hibernate 7.4 | JDBC |
|---|---|---|---|
| Statements, page | 12 | 12 | 10 |
| Statements, save | 3 | 8.5 | 5.5 |
| Allocated, page | 1.8 MiB | 0.6 MiB | 0.15 MiB |
| Allocated, save | 70 KiB | 46 KiB | 5 KiB |

Read together:

* **Page:** the ORM's median is within 1.06 to 1.18 of Hibernate's after G3-F1 and G3-F2 (1.39 before). Its p99 is
  lower than Hibernate's in two of three runs and in the quiet one. Hand-written JDBC is 2.5 times faster than either.
* **Save:** the ORM sends 3 statements where Hibernate sends 8.5; its median lies between 0.91 and 1.36 of
  Hibernate's, its p99 is lower in every run (one statement, no batch flushes).
* **Allocation:** the ORM allocates three times what Hibernate does for a page: the JSON text of every row, its parse
  tree, then the entities. This is the largest gap the bench shows (G3-F3 below).
* **A-O7** (decoding JSON is not the bottleneck on the JVM): **supported** for the client side. The ORM spends 70 % of
  the page time waiting for statements, which includes PostgreSQL building the JSON; the remaining 30 % holds parsing,
  decoding and hydration together. The server side is the cost: the same load step returns typed rows in 56 µs and
  JSON rows in 83 µs on the quiet machine (E-O23).

## 4. What G3 still lacks

* **A network hop.** Every run is on loopback. With a real hop the round trips dominate and the ORM's save (3
  statements) gains on Hibernate's (8.5); the page has the same count on both. Needs a second machine, which this
  laboratory does not have.
* **A quiet machine.** The final runs shared the CPU with another session's build (E-O27). Repeat them when no other
  session is busy.
* **`scala-ee-json` against binary decoding and wire fidelity on every target:** with phase 4 (Node.js, native
  image).
* **G3-F3, allocation:** reading the rows into `Json` values before decoding allocates twice. A decoder that reads
  the text straight into the columns' codecs would halve it; after 1.0 unless the pilot shows the cost.

G3 is therefore **met on the JVM over loopback** for the comparison it can make here (within 1.2 of Hibernate's page
median, better tails, fewer statements per save), and **open** for the network hop, a quiet repeat and the other
targets.
