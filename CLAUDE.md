# Scala EE ORM — instructions for agents

## What this project is

The ORM of the Scala EE family: aggregates of property-based Scala 3 classes (Scala EE Property, Reflection) on
PostgreSQL 19, one atomic SQL statement and one round trip per ordinary operation, on the JVM, in a native image and on
Node.js (WebAssembly with JSPI).

State (2026-12-08): architecture draft 0.6 (`docs/ARCHITECTURE.md`) with the owner's decisions of 2026-12-08: Q-O1,
Q-O3 to Q-O6 and Q-O8 to Q-O11 as recommended, Q-O5 as WebAssembly with JSPI (one direct-style `Session`, no
`AsyncSession`; XR-O1 to the JSON mapper, not sent); Q-O7 and Q-O12: collections and references load on access, in
chunks set by `@BatchSize` like Hibernate's, fetch plans withdrawn (Q-O2; XR-O2 to Property, XR-O3 to the mapper, not
sent). Q-O13 (LoadInBatch everywhere) and Q-O14 (@BatchSize counts owners, default 1, Ref.get lazy) as recommended. The build has empty `api` and `core` rows; no ORM code yet. AP0 waits for PostgreSQL
19, which the owner installs himself (18 runs as a service): install nothing, start no PoC before his word.

Everything starts from `docs/ARCHITECTURE.md`; cite its sections and ids (Q-On, A-On, R-On, E-On, XR-On).

## Rules

* Run sbt only from PowerShell (`sbt --server "a; b"`), never through Git Bash's `powershell.exe`.
* Siblings come from `~/.ivy2/local` (Property 1.0.0-SNAPSHOT, Reflection 1.0.0). Never change their repositories.
* No `lazy val` in library code; no run-time reflection (Reflection's registry only).
* Documents and code in English; the owner writes German, answer him in German.
* Local commits only; never push, tag, add a remote or publish without the owner. Nothing goes to Maven Central before
  the family's joint release; the owner signs and uploads.
* `docs/evidence/` holds the experiments of drafts 0.2 and 0.3 unchanged.
