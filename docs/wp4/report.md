# WP4: tooling (10.4, 14.6)

Done 2026-12-09, draft 0.59. The plan's items (`ORM-1.1-PLAN.md`, WP4) and where each landed:

| Item | Built |
|---|---|
| Source positions in `ormValidate` findings (10.4) | No request to Reflection was needed: its generator writes a positions resource per module since its phase 6a (`SourcePositions`, CDI's RR-12), in 1.0 already. `validator.Positions` reads those of every module the registry lists from the forked JVM's class path and resolves what a finding names: the `Class.member` before the message's first colon (a mapping error names the member it refuses), else the subject's first word; a member by its class's properties, else the class. The task prints `[ORM003] Batch.parts: @BatchSize(0): at least 1 (Q-O14) (bad/src/main/scala/bad/Bad.scala:7:21)` (the scripted test's line); a module generated without positions prints the finding as before. `Diagnostic` is unchanged (no API change) |
| The scripted test against the published plugin | `sbt-scala-ee-orm/src/sbt-test/orm/validate`, run by `sbt --server "sbtScalaEeOrm/scripted"`: `scriptedDependencies` publishes every module locally, then a fresh build with the published `sbt-scala-ee-reflection` and `sbt-scala-ee-orm` checks that a model passes `ormValidate`, that `ormMigrationPreview` plans on a SQLite file with the application's settings, that a module with `@BatchSize(0)` fails `ormValidate`, and that its finding names `bad/src/main/scala/bad/Bad.scala:7:21` |
| `ormMigrationPreview` with the application's options | `ddl.MigrationSettings` (a trait with `def options: MigrationOptions`, `@reflect` inherited) and the setting `ormMigrationSettings := Some("app.Migrations")`: the forked JVM finds the object through Reflection's registry (no run-time reflection) and previews with its approvals, backfills and hooks (nothing runs); an unknown name or a class that is no such object is an error that names it |

Tests: `Phase3Suite` "WP4: ormValidate names the source position …" (the member's line, the class's file),
"WP4: ormMigrationPreview with the application's MigrationSettings" (`Wp4Settings` in `BadModel.scala`), and the
scripted test.

The scripted test publishes all 31 rows first, so it is not part of the regular regression; it runs before a release
(WP9).