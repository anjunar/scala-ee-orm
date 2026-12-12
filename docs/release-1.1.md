# Releasing 1.1.0

Released on 2026-12-13 (the last section). Below is the state of 2026-12-09, before the release, as it was checked then.

## What was checked on `master`

| Gate | Result |
|---|---|
| Tests | `pocTests/testFull; pilotGallery/testFull; pilotUser/testFull`: 289 tests pass (with F-C4-9 to F-C4-13) |
| Binary compatibility | `apiCheck` (MiMa and TASTy-MiMa) PASS against 1.0's rows, the `1.0.x` branch's `publishLocal` (`1.0.0-SNAPSHOT`) |
| Runtimes | `conformanceCheck` PASS: the JVM, a native image and Node.js linked to WebAssembly on PostgreSQL; the JVM, a native image, Node.js and the browser's worker on SQLite; G2 through the web stack on WebAssembly |
| The sbt plug-in | `sbtScalaEeOrm/scripted` PASS (it publishes every module locally first) |
| A clean build | `compile; Test/compile; g3Bench/compile; sbtScalaEeOrm/compile` in a fresh worktree, no error |
| Rows | `publishLocal; sbtScalaEeOrm/publishLocal`: 31 rows |

## Before the release

1. **ORM 1.0.0** is released from `1.0.x` (the family's second wave). Then compare against it:
   `SCALA_EE_API_BASELINE=1.0.0` (or the default in `project/ApiCheck.scala`) and `sbt apiCheck` again.
2. **The siblings at 1.1.0 on Maven Central**, which the ORM's rows depend on (`build.sbt`, the `…V` values):
   Reflection (`-api`), Property (`property`, `-path`, `-resolution`, `-policy`, `-policy-cdi`), the JSON mapper
   (`scala-ee-json`, `-json-mapper`), Validation (`validation`, `-validation-property`), CDI (`-cdi-api`), Servlet
   (`-http`, `-servlet-api`, `-servlet`), JAX-RS (`-jax-rs-api`, `-jax-rs-json-mapper`, `-jax-rs-servlet`). The
   tests use more of them (CDI's runtime and test kit, Servlet's test kit, JAX-RS's runtime, Property's policy test
   kit), which are not in the published POMs.

## The release (D1, as the family did for 1.0)

1. A release clone (`IdeaProjects\_release\scala-ee-orm`): `sbt clean` deletes `target\`, and in the working copy
   `target\pg19lab` is the laboratory; `scripts/publish-central.ps1` refuses to build where it exists.
2. In the clone, a branch `1.1.x` from `master`; the release commit: `version.sbt` at `1.1.0`, every sibling version in
   `build.sbt` at its released `1.1.0`.
3. The gates above in the clone, against the laboratory on 127.0.0.1:54329 (it runs from the working copy).
4. An annotated tag `v1.1.0`.
5. `sbt --server publishAllSigned` (the aggregate's rows and the sbt plug-in, staged in `target\sona-staging`); look at
   the POMs; then `pwsh -File scripts/publish-central.ps1 -SkipPublishSigned -PublishingType USER_MANAGED`. The script
   checks 31 rows, each with POM, JAR, sources, documentation and signatures, and uploads the bundle; release it in the
   Portal after the siblings it depends on are PUBLISHED.
6. After it: `1.1.x` to `1.1.1-SNAPSHOT`, `master` to `1.2.0-SNAPSHOT`, the API baseline to `1.1.0`.

## Open, not blocking the release

* E2: the stack's move rehearsed on a copy of production data (WP18 ran on the laboratory only), with the owner's yes.
* D6: Safari and a network hop for G2; G3's network hop and a quiet repeat.

## 1.1.0, released on 2026-12-13

The twelve members of the family were published together, on the owner's word: in a release clone the branch `1.1.x`,
the release commit and the tag `v1.1.0`, the signed bundle from that tag, the upload as `USER_MANAGED`, and the Portal's
release of each member after the ones it depends on. Every sibling and plug-in is named at 1.1.0. `1.1.x` goes on as
1.1.1-SNAPSHOT and `master` as 1.2.0-SNAPSHOT, both on the siblings' releases from Maven Central; the API is compared with 1.1.0 from here on.
