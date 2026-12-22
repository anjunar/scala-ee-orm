# `ormValidate` before the tests, `run` and `package` (1.2)

Draft 0.75, 2026-12-22. The second package of the roadmap's first phase, on the owner's word of that day. A mapping that
compiles can still be wrong: `@Unique("uq_blog_tag_slug", "slugg")` on a class whose member is `slug` passed the build
and its tests, and the server did not start. `ormValidate` finds it (ORM005) but ran only where a build asked for it.
The package is done when such a key stops the build without a setting, and the Scala EE Blog has the check.

## What 1.1.0 did, and what 1.2 does

| | 1.1.0 | 1.2 |
|---|---|---|
| `ormValidateOn` by default | empty | `Set("test", "run", "package")`, the names and the default of `cdiValidateOn` |
| `test` in it | sbt's `test` alone | `test`, `testFull`, `testOnly`, `testQuick` |
| `run` in it | ignored | `run`, `runMain`, `bgRun`, `bgRunMain` |
| `testFull` over a broken mapping with `Set("test")` | success | fails |
| A second run over the same classes | a new JVM, 0.6 to 1.1 s | from sbt's action cache, none |
| A Scala.js module | ended with "No ReflectionProvider found" | validated |
| A schema error (ORM005) in the blog | the names of all seven roots, no position | `BlogTag` and `BlogTag.scala:12:7` |

**Order.** `Task.dependsOn` starts a task only after the validation has passed, so no test and no program runs after a
finding. The scripted test sees it by the files they would leave.

**A plug-in of its own.** `ScalaEeOrmValidateFirstPlugin` holds the hooks and is enabled with `ScalaEeOrmPlugin`. sbt
applies the settings of plug-ins that do not require one another in no order a plug-in can choose; Scala.js's plug-in
defines `run` anew and dropped the hook. A plug-in that requires `ScalaEeOrmPlugin` comes after both.

**The cache.** Its key is the content of the forked JVM's class path and `ormRoots`. A finding is kept as well and logged
again on every run. A run that crashed is not kept. The lines with which a JVM names the options of its environment
(`Picked up JAVA_TOOL_OPTIONS`) are left out.

**Scala.js.** The validator runs on the JVM over the class files the compiler writes beside the IR. The ORM, Property and
Reflection come in the validator's JVM variants, which stand before the module's libraries on the class path; what else a
mapped class names comes from the platform's JARs, which carry class files too. Nothing is resolved in addition.

**Positions.** The ORM's exceptions begin with `[scala-ee-orm] `, so that the class or member a message names was never
read from it, and a finding had the position of its subject only. ORM005's subject was every root of the schema; it is
the class the message names now, and every root where it names none (two classes of one table).

## What a build notices

A module that enables the plug-in and has findings fails where it passed. `ormRoots` leaves classes out;
`ormValidateOn := Set.empty` switches the check off. A run from an IDE over sbt's build server is not covered.

## The blog

`scala-ee-blog-projekt` enables the plug-in in `backend`. Until 1.2 is released it does so with 1.1.0 and names the
missing hooks itself (`testFull`, `run`), on the JVM row. Its server is usually built by `assets` and started by
`npm start`, which none of sbt's tasks above covers, so `assets`, `assetsRelease` and `jvmClasspath` depend on
`ormValidate` too. After an edit of the model `assets` takes about 6.5 s instead of 4.5 s, without a change 1.1 s instead
of 0.4 s (4 cores, Linux, a warm sbt server); a build from nothing takes as long as before, 46 s.

## What was run

On Linux (x64), JDK 25, sbt 2.1.2, Node.js 26.15.1, PostgreSQL 19.0:

* `sbtScalaEeOrm/scripted`: `orm/validate` and the new `orm/validate-first`, both passed.
* `pocTests/testFull`: 303 of 303, one new (`Phase3Suite`, the subject and the position).
* `apiCheck` against 1.1.0: PASS.
* The blog with 1.1.0: with the wrong key `assets`, `jvmClasspath`, `test`, `testFull`, `package` and `run` fail with
  ORM005; with the right one `assets`, `test` and `testFull` pass, and the server starts by `run` and by `npm start`.
* The blog with this version in a copy: `assets`, `testFull` on both platforms and `test` fail with ORM005 at
  `BlogTag.scala:12:7`; with the right key it passes.

Not run: Windows, an IDE.
