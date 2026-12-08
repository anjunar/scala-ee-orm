# G3-F3, allocation per page: report

**8 December 2026 · architecture draft 0.17 · PostgreSQL 19.0 (the laboratory, loopback), JDK 25, Scala 3.9.0**

G3 (`docs/g3/report.md`, E-O27) found the ORM allocating three times what Hibernate 7.4 does for a page of 50 orders:
1.8 MiB against 0.6 MiB. This report covers G3-F3: where the bytes went, what changed, and what the change does to
allocation and latency. The public API is unchanged; every change is in `private[orm]` code.

The owner's guidance for this work (2026-12-08) was to keep high memory use where reducing it is cumbersome and does
not help performance. The changes below were kept because the measurement shows they also shorten the page (section 3).
Reductions that would only save bytes, or that need other repositories, were not made (section 4).

## 1. How it was measured

* **Profile:** `g3-bench/…/G3AllocProbe.scala` runs the ORM's page of the G3 bench alone, on the data a `g3Bench` run
  left in `orm_g3`. It prints the bytes the calling thread allocates per page. It was run with JFR's `profile` settings;
  `jdk.ObjectAllocationSample` weights were summed by the first ORM frame and by class (E-O33). To profile again, add
  `-XX:StartFlightRecording=filename=…,settings=profile` to `g3Bench`'s `javaOptions` for the run. An environment
  variable does not work for this: the sbt server keeps its settings, including the env-derived one, until the build changes.
* **Before and after:** the full `g3Bench` was run four times, alternating between a worktree of `9f83a7c` (before) and
  the changed tree (after). Each run used the same data (`reuse`). The runs were pinned to the P-cores (sbt, the forked
  JVM and the laboratory's postmaster with its processes) and taken under `LOADRUN.lock` (E-O32). Each run measures
  Hibernate and JDBC in the same JVM, so ratios within a run are the comparison. Absolute times drift between runs.
* **Caveat:** the after runs recorded a JFR profile, which the build had kept from the profiling. That slows the ORM
  and its contenders in that JVM alike, and if anything slows the after runs' absolute times.

## 2. Where the bytes went, and what changed

Before, by first ORM frame: the rows' JSON parse (`Json.parse` in the load steps and queries) about 15 %, `fill` about
12 %, constructing entities about 11 %, pgJDBC's row reading about 9 %, snapshots about 20 % (each column encoded to
`Json` into a `Map`, then compared as JSON), `timestamptz` decoding about 4 %, and the collection states' `LinkedHashMap`s
about 6 %.

| Change | Where | What it saves |
|---|---|---|
| Snapshots keep the column values, not their JSON | `Session.scala`: `Columns`, `ColumnMapping.value` | One `Json` encoding per column and entity at load, and a `Map` per entity. The diff compares by identity first and encodes only values that differ by identity. Every value a codec takes is immutable, so comparing the encoded JSON means what it meant before. `PropertyChange` still carries JSON. |
| Collection states in two small arrays | `CollectionStates` | A `LinkedHashMap` per entity. |
| A row reader for the database's JSON rows | `core/RowReader.scala` | `Json.parse` fills a 32-slot vector builder per array. The reader gathers elements on a stack it keeps and copies them once into a vector of the right size. It gives the same `Json` values (`RowReaderSuite`: 3,000 random documents, compact, indented and spaced). |
| `timestamptz` without the formatter | `core/Timestamps.scala` | `OffsetDateTime.parse` allocates a parsed state and a field map per value. PostgreSQL's shape is read directly. Any other shape, or a value out of range, goes to `OffsetDateTime.parse` (`TimestampsSuite`: 20,000 random instants and offsets). |
| `int4` and `int8` from the lexeme | `Codec` | A `BigDecimal` per number. Other forms (`5.0`, an exponent) still go through `BigDecimal`. |
| `EntityMapping.written` kept once known | `core/Mapping.scala` | A filtered vector per element snapshot. |
| Smaller fixes | `fill`, `elementSnapshots`, `uuidArray`, `holderOf` | Tuples, `zipWithIndex`, `mkString` and folds over empty paths. |

After, the largest shares lie outside the ORM's reach: Property's nodes, made by the entity constructors (`ScalarNode`
13 %), and pgJDBC's bytes and strings for the row text (`byte[]` 25 % across the board). The rest are the strings of
the rows' values and the entities themselves (E-O33).

## 3. Results

| Per page (50 orders), E-O32 | before, run 1 | before, run 3 | after, run 2 | after, run 4 |
|---|---|---|---|---|
| ORM allocation | 1,907 KiB | 1,953 KiB | 1,164 KiB | 1,191 KiB |
| Hibernate 7.4 allocation | 605 KiB | 631 KiB | 621 KiB | 645 KiB |
| ORM / Hibernate allocation | 3.15 | 3.10 | 1.88 | 1.85 |
| ORM p50 / Hibernate p50 | 1.24 | 1.19 | 1.10 | 1.07 |
| ORM p99 / Hibernate p99 | 1.05 | 0.95 | 0.81 | 0.99 |

| Per save, E-O32 | before, run 1 | before, run 3 | after, run 2 | after, run 4 |
|---|---|---|---|---|
| ORM allocation | 81 KiB | 85 KiB | 60 KiB | 62 KiB |
| ORM p50 / Hibernate p50 | 1.44 | 1.33 | 1.41 | 1.32 |

* **Allocation:** about 1.93 MiB down to 1.18 MiB per page (−39 %), and 83 KiB down to 61 KiB per save (−27 %). The
  ORM now allocates 1.9 times Hibernate's bytes for a page, down from 3.1.
* **Latency:** the page's median moved from 1.19 to 1.24 times Hibernate's to 1.07 to 1.10 times, about 10 % shorter.
  Its p99 stays at or below Hibernate's. The save is unchanged: 83 to 87 % of its time is the statement.
* **Statements:** unchanged (12 per page, 3 per save).
* **Checks:** `pocTests/testFull` 72 tests, including `RowReaderSuite` and `TimestampsSuite`; `pilotGallery/testFull`
  3 tests; `conformanceCheck` PASS on the JVM, WebAssembly with JSPI and the native image. All checked in the logs.

These are four runs on loopback. The changes were measured together, so the latency gain is not split by change.

## 4. What was not done, and why

* **Decoding the row text straight into the codecs, without a `Json` tree.** The G3 report's suggestion would save
  most of what remains of the parse (about 15 %). The codecs take `Json` (`Codec.decode`), so this needs a second
  decoding path for every codec, including the user codecs of 3.4. That is invasive. Following the owner's guidance it
  waits until a pilot shows the cost.
* **Property's nodes (`ScalarNode`, `SetNode`, `ListNode`), about 17 %, and pgJDBC's text, about 25 %.** These are in
  Property's construction of entities and in the driver, outside this repository. Property is frozen for 1.0. Binary
  rows from pgJDBC would cost the JSON fidelity that `Json` gives on every target (G2).
* **`Json.Num` without validating its lexeme.** The unchecked constructor is `private[json]` in `scala-ee-json`, which
  is frozen. The row reader validates each number through the public `Json.Num(lexeme)`, which costs little.
* **The loader closure per collection and owner** (`c.unload(e, () => loadCollection(e, st))`, about 2 %). Property 7.9
  takes a loader function, so it stays.

G3-F3 is therefore **reduced, not closed**. The remaining gap to Hibernate is the price of the JSON rows and of
Property's nodes. On the owner's guidance it is accepted while it costs no performance.
