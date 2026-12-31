// Scala EE ORM: root build (docs/ARCHITECTURE.md 10.2, draft 0.7).
//
// Layout (10.2; modules are added as the phases of 15 build them)
//   api/    scala-ee-orm-api: Entity, Root, Ref, Fetch, annotations, exceptions. JVM and Scala.js; browser models need
//           no driver.
//   core/   scala-ee-orm-core: the relational mapping, plan compilation, diff, the JSON wire codec, session state.
//           JVM and Scala.js; no driver, never waits (10.1).
//   jdbc/   scala-ee-orm-jdbc: the connection source over pgJDBC (JVM), built with AP0.
//   poc-tests/ AP0 on PostgreSQL 19 (docs/ap0/report.md); not published.
//   node/   scala-ee-orm-node: the same direct Session over node-postgres on WebAssembly with JSPI (Q-O5). Phase 4.
//
// The siblings come from Maven Central. PostgreSQL 15 is the baseline, 19 the laboratory (Q-O4).
//
// The Scala Next axis: SCALA_EE_SCALA_VERSION, read when the build is loaded, sets the Scala version of the whole
// build, as in the siblings. Default: 3.9.0 (LTS).

import com.jsuereth.sbtpgp.PgpKeys.gpgCommand
import org.scalajs.linker.interface.{ESVersion, ModuleKind, OutputPatterns}

lazy val releaseScalaVersion = "3.9.0"

lazy val scalaV: String =
  sys.env.get("SCALA_EE_SCALA_VERSION").map(_.trim).filter(_.nonEmpty).getOrElse(releaseScalaVersion)

ThisBuild / organization         := "com.anjunar"
ThisBuild / organizationName     := "Anjunar"
ThisBuild / organizationHomepage := Some(uri("https://github.com/anjunar"))
// The metadata of the published POMs, as in the siblings: MIT, the owner's choice for every member of the family
// (2026-12-05). No e-mail address is published.
ThisBuild / description   := "Scala EE ORM: aggregates of property-based Scala 3 classes on PostgreSQL and SQLite, one statement per operation."
ThisBuild / homepage      := Some(uri("https://github.com/anjunar/scala-ee-orm"))
ThisBuild / scmInfo       := Some(ScmInfo(uri("https://github.com/anjunar/scala-ee-orm"), "scm:git:https://github.com/anjunar/scala-ee-orm.git"))
ThisBuild / developers    := List(Developer("anjunar", "Patrick Bittner", "", uri("https://github.com/anjunar")))
ThisBuild / licenses      := List(License.MIT)
ThisBuild / pomIncludeRepository := { _ => false }
ThisBuild / publishMavenStyle    := true
ThisBuild / publishTo := {
  if (isSnapshot.value) Some("central-snapshots" at "https://central.sonatype.com/repository/maven-snapshots/")
  else localStaging.value
}
// A release (WP9): every published row signed and staged in target/sona-staging, the aggregate's and the sbt plug-in's
// (not aggregated); scripts/publish-central.ps1 uploads the bundle. Run from a release clone, never here with the
// laboratory in target/ (docs/release-1.1.md).
addCommandAlias("publishAllSigned", "; publishSigned; sbtScalaEeOrm/publishSigned")
Global / gpgCommand := {
  val windowsDefault = file("C:/Program Files/GnuPG/bin/gpg.exe")
  sys.env.get("GPG_COMMAND")
    .orElse(if (windowsDefault.exists()) Some(windowsDefault.getAbsolutePath) else None)
    .getOrElse("gpg")
}
ThisBuild / versionScheme := Some("early-semver")
ThisBuild / scalaVersion  := scalaV
ThisBuild / scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked")

// 1.1 (14.7, D1; WP0): the JVM row of every module published in 1.0 is compared with 1.0 (MiMa's plug-in resolves it;
// `apiCheck` runs MiMa and TASTy-MiMa on it), as in the JSON mapper and Property. 1.0 was never
// published, so `SCALA_EE_API_BASELINE` names the version to compare with (project/ApiCheck.scala). Only on the Scala version
// releases are built with: another compiler writes other generic signatures. The modules new in 1.1 have no baseline.
ThisBuild / mimaFailOnNoPrevious := false
lazy val apiBaselineSettings = Seq(
  mimaPreviousArtifacts := ApiCheck.releaseFor(scalaVersion.value).map(v => organization.value %% moduleName.value % v).toSet
)

lazy val propertyV   = "2.0.0"
// Reflection 1.1 on master since 2026-12-08, in line with the siblings: annotations built by a secondary constructor get
// an instance (WP13's widened @Column keeps 1.0's @Column(name) as one). The 1.0.x branch stays on Reflection 1.0.1.
lazy val reflectionV = "2.0.0"
lazy val jsonV       = "2.0.0"
lazy val munitV      = "1.2.0"
lazy val pgJdbcV     = "42.7.13"
lazy val sqliteJdbcV = "3.54.1.0"
lazy val validationV = "2.0.0"

// The API: Entity, Root, Ref, annotations, exceptions. Reflection's plugin describes what carries @reflect, and
// @reflect is inherited: every entity class of an application is described through Entity.
lazy val api = projectMatrix
  .in(file("api"))
  .withId("api")
  .enablePlugins(ScalaEeReflectionPlugin)
  .settings(
    name            := "scala-ee-orm-api",
    reflectionScope := ReflectionScope.Annotated,
    libraryDependencies ++= Seq(
      "com.anjunar" %% "scala-ee-reflection-api" % reflectionV,
      "com.anjunar" %% "scala-ee-property"       % propertyV,
      "com.anjunar" %% "scala-ee-property-path"  % propertyV
    )
  )
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = apiBaselineSettings)
  .jsPlatform(scalaVersions = Seq(scalaV))

// The core: mapping, statement texts, the session over the connection SPI (10.1). No driver, never waits itself.
lazy val core = projectMatrix
  .in(file("core"))
  .withId("core")
  .dependsOn(api)
  .settings(
    name := "scala-ee-orm-core",
    libraryDependencies ++= Seq(
      "com.anjunar" %% "scala-ee-property-resolution" % propertyV,
      "com.anjunar" %% "scala-ee-json"                % jsonV
    )
  )
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = apiBaselineSettings)
  .jsPlatform(scalaVersions = Seq(scalaV), settings = Seq(
    // java.time on Scala.js (the codecs of timestamps and dates), as the family's time modules use it
    libraryDependencies += "io.github.cquiroz" %% "scala-java-time" % "2.6.0"
  ))

// The connection source over pgJDBC (JVM).
lazy val jdbc = projectMatrix
  .in(file("jdbc"))
  .withId("jdbc")
  .dependsOn(core)
  .settings(
    name                := "scala-ee-orm-jdbc",
    libraryDependencies += "org.postgresql" % "postgresql" % pgJdbcV
  )
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = apiBaselineSettings)

// The ORM DDL manager (14.6; 1.1): the schema migrated from the last applied model, kept in a history table; after the
// application's hibernate-ddl-manager. JVM and Scala.js (it runs over the ConnectionSource); PostgreSQL's backend here.
lazy val ddl = projectMatrix
  .in(file("ddl"))
  .withId("ddl")
  .dependsOn(core, schema)
  .settings(name := "scala-ee-orm-ddl")
  .jvmPlatform(scalaVersions = Seq(scalaV))
  .jsPlatform(scalaVersions = Seq(scalaV))

// SQLite beside PostgreSQL (Q-O16, 14.4; 1.1): the dialect, its statements and its query leaves. JVM and Scala.js; no
// driver.
lazy val sqlite = projectMatrix
  .in(file("sqlite"))
  .withId("sqlite")
  .dependsOn(ddl)
  .settings(name := "scala-ee-orm-sqlite")
  .jvmPlatform(scalaVersions = Seq(scalaV))
  .jsPlatform(scalaVersions = Seq(scalaV))

// The connection source over sqlite-jdbc (JVM; its native libraries are in its JAR), from the Coursier cache.
lazy val sqliteJdbc = projectMatrix
  .in(file("sqlite-jdbc"))
  .withId("sqliteJdbc")
  .dependsOn(sqlite)
  .settings(
    name                := "scala-ee-orm-sqlite-jdbc",
    libraryDependencies += "org.xerial" % "sqlite-jdbc" % sqliteJdbcV
  )
  .jvmPlatform(scalaVersions = Seq(scalaV))

// The connection source over node:sqlite (Node.js 22.5 or later, built in; synchronous, so plain JavaScript runs it).
lazy val sqliteNode = projectMatrix
  .in(file("sqlite-node"))
  .withId("sqliteNode")
  .dependsOn(sqlite)
  .settings(name := "scala-ee-orm-sqlite-node")
  .jsPlatform(scalaVersions = Seq(scalaV))

// The browser (Q-O17, 14.5): the connection source over sqlite-wasm (npm @sqlite.org/sqlite-wasm, an ES module), in a Web
// Worker on OPFS (`opfs-sahpool`), one tab through a Web Lock. Scala.js only.
lazy val sqliteBrowser = projectMatrix
  .in(file("sqlite-browser"))
  .withId("sqliteBrowser")
  .dependsOn(sqlite)
  .settings(name := "scala-ee-orm-sqlite-browser")
  .jsPlatform(scalaVersions = Seq(scalaV))

// The schema module (9): comparison with the database, `validate`, `apply-safe`, `plan`. The derivation itself is in the
// core (`core.Schema`), which the laboratory and the tests use.
lazy val schema = projectMatrix
  .in(file("schema"))
  .withId("schema")
  .dependsOn(core)
  .settings(name := "scala-ee-orm-schema")
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = apiBaselineSettings)
  .jsPlatform(scalaVersions = Seq(scalaV)) // the catalogue reader runs in the DDL manager on Node.js too (14.6)

// The build-time checks (10.4): `ormValidate` without a database, `ormVerify` with one, `ormMigrationPreview` (14.6) the DDL
// manager's plan, on PostgreSQL or SQLite. The sbt plugin runs its `Main` in a forked JVM over the application's class path.
lazy val validator = projectMatrix
  .in(file("validator"))
  .withId("validator")
  .dependsOn(jdbc, schema, ddl, sqliteJdbc)
  .settings(name := "scala-ee-orm-validator")
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = apiBaselineSettings)

// Scala EE Validation before every save (8.3, Validation 9.6, XR-V4): the hook, the value access and a traversal policy that
// never loads and never follows a Ref.
lazy val validation = projectMatrix
  .in(file("validation"))
  .withId("validation")
  .dependsOn(core)
  .settings(
    name := "scala-ee-orm-validation",
    libraryDependencies ++= Seq(
      "com.anjunar" %% "scala-ee-validation"          % validationV,
      "com.anjunar" %% "scala-ee-validation-property" % validationV
    )
  )
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = apiBaselineSettings)
  .jsPlatform(scalaVersions = Seq(scalaV))

// The CDI integration (8.3, 10.4): the request's session, @Transactional, save events; on Scala EE CDI 1.1
// for its TransactionServices SPI (WP10).
lazy val cdiV = "2.0.0"

lazy val cdi = projectMatrix
  .in(file("cdi"))
  .withId("cdi")
  .dependsOn(core)
  .enablePlugins(ScalaEeReflectionPlugin)
  .settings(
    name                  := "scala-ee-orm-cdi",
    reflectionScope       := ReflectionScope.Annotated,
    libraryDependencies   += "com.anjunar" %% "scala-ee-cdi-api" % cdiV,
    // the client proxy of the request-scoped CurrentSession is generated here, so that an application registers no shape
    reflectionProxyShapes := Seq(Seq("com.anjunar.scalaee.orm.cdi.CurrentSession"))
  )
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = apiBaselineSettings)
  .jsPlatform(scalaVersions = Seq(scalaV))

// The JSON mapper adapter (4.3.1): identities, a resolver over the session, references as ids. The mapper stays
// independent of the ORM; 1.1 at least, for references and owner pointers (WP7).
lazy val jsonMapperV = "2.0.0"

lazy val jsonMapper = projectMatrix
  .in(file("json-mapper"))
  .withId("jsonMapper")
  .dependsOn(core)
  .settings(
    name                := "scala-ee-orm-json-mapper",
    libraryDependencies += "com.anjunar" %% "scala-ee-json-mapper" % jsonMapperV
  )
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = apiBaselineSettings)
  .jsPlatform(scalaVersions = Seq(scalaV))

// The servlet integration (8.3, Servlet XR-S7): a session per request in a filter. The container stays independent of
// the ORM.
lazy val servletV = "2.0.0"

lazy val servlet = projectMatrix
  .in(file("servlet"))
  .withId("servlet")
  .dependsOn(core)
  .settings(
    name                := "scala-ee-orm-servlet",
    libraryDependencies += "com.anjunar" %% "scala-ee-servlet-api" % servletV
  )
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = apiBaselineSettings)
  .jsPlatform(scalaVersions = Seq(scalaV))

// The REST unit of work (docs/uow/design.md 5, A-RS2; 1.1): a provider on the stages of Scala EE JAX-RS 1.1 that opens a
// UnitOfWork per request and commits a write before the response is written. New in 1.1.
lazy val jaxRsV = "2.0.0"

lazy val rs = projectMatrix
  .in(file("rs"))
  .withId("rs")
  .dependsOn(core, cdi)
  .enablePlugins(ScalaEeReflectionPlugin)
  .settings(
    name                := "scala-ee-orm-rs",
    reflectionScope     := ReflectionScope.Annotated,
    // Servlet's `Suspension` (1.1, WP5): a wait for the database is one of its suspensions; the small `http` module only
    libraryDependencies ++= Seq("com.anjunar" %% "scala-ee-jax-rs-api" % jaxRsV, "com.anjunar" %% "scala-ee-http" % servletV)
  )
  .jvmPlatform(scalaVersions = Seq(scalaV))
  .jsPlatform(scalaVersions = Seq(scalaV))

// The ORM behind JAX-RS's JSON module (1.1, A-O14): the request's roots loaded through its unit of work
// (`OrmEntityLoader`) and a client's version checked before the mapper plans (`OrmVersionCheck`).
lazy val rsJson = projectMatrix
  .in(file("rs-json"))
  .withId("rsJson")
  .dependsOn(rs, jsonMapper)
  .enablePlugins(ScalaEeReflectionPlugin)
  .settings(
    name                := "scala-ee-orm-rs-json",
    reflectionScope     := ReflectionScope.Annotated,
    libraryDependencies += "com.anjunar" %% "scala-ee-jax-rs-json-mapper" % jaxRsV
  )
  .jvmPlatform(scalaVersions = Seq(scalaV))
  .jsPlatform(scalaVersions = Seq(scalaV))

// The adapter for Property Policy (policy 9.4, 11.3, XR-PP2; its phase PP4): a store of sharings, conditions as query
// predicates, `Ref` as a reference wrapper. The policy stays independent of the ORM.
lazy val policy = projectMatrix
  .in(file("policy"))
  .withId("policy")
  .dependsOn(core)
  .enablePlugins(ScalaEeReflectionPlugin)
  .settings(
    name                := "scala-ee-orm-policy",
    reflectionScope     := ReflectionScope.Annotated,
    libraryDependencies ++= Seq(
      "com.anjunar" %% "scala-ee-property-policy" % propertyV,
      // OrmSharingFacts implements its PolicyFacts (1.1): the policy and CDI's api, no CDI runtime
      "com.anjunar" %% "scala-ee-property-policy-cdi" % propertyV
    )
  )
  .jvmPlatform(scalaVersions = Seq(scalaV), settings = apiBaselineSettings)
  .jsPlatform(scalaVersions = Seq(scalaV))

// The connection source over node-postgres (10.1): the same direct `Session` on Node.js linked to WebAssembly with
// JSPI (Q-O5). node-postgres comes from this project's node_modules (`npm install`, 14.2 decision 8), not from sbt.
lazy val node = projectMatrix
  .in(file("node"))
  .withId("node")
  .dependsOn(core)
  .settings(name := "scala-ee-orm-node")
  .jsPlatform(scalaVersions = Seq(scalaV))

// G2 (15, docs/phase4/report.md): the slice's conformance program, one model and one program for every runtime; the
// runners below link it for HotSpot and for Node.js on WebAssembly. Not published.
lazy val conformance = projectMatrix
  .in(file("conformance"))
  .withId("conformance")
  .dependsOn(core)
  .enablePlugins(ScalaEeReflectionPlugin)
  .settings(
    name            := "scala-ee-orm-conformance",
    publish / skip  := true,
    reflectionScope := ReflectionScope.Annotated
  )
  .jvmPlatform(scalaVersions = Seq(scalaV))
  .jsPlatform(scalaVersions = Seq(scalaV))

lazy val conformanceJvm = project
  .in(file("conformance-jvm"))
  .dependsOn(conformance.jvm(scalaV), jdbc.jvm(scalaV), sqliteJdbc.jvm(scalaV))
  .enablePlugins(ScalaEeReflectionPlugin)
  .settings(
    name           := "scala-ee-orm-conformance-jvm",
    scalaVersion   := scalaV,
    publish / skip := true,
    run / fork     := true,
    run / javaOptions += "-Dstdout.encoding=UTF-8"
  )

/** Scala.js on WebAssembly with JSPI: an ES module, `.mjs`, as in Scala EE Servlet. */
lazy val conformanceWasm = project
  .in(file("conformance-wasm"))
  .dependsOn(conformance.js(scalaV), node.js(scalaV), servlet.js(scalaV), cdi.js(scalaV), rs.js(scalaV))
  .enablePlugins(ScalaJSPlugin, ScalaEeReflectionPlugin)
  .settings(
    name           := "scala-ee-orm-conformance-wasm",
    scalaVersion   := scalaV,
    publish / skip := true,
    reflectionScope := ReflectionScope.Annotated,
    // 1.1, WP5 (P4-F1): the web stack the interleaved requests go through, Servlet's container under direct style and
    // CDI's container (its test kit starts it from named classes; no CDI plug-in)
    libraryDependencies ++= Seq(
      "com.anjunar" %% "scala-ee-servlet"     % servletV,
      "com.anjunar" %% "scala-ee-cdi-testkit" % cdiV,
      "com.anjunar" %% "scala-ee-jax-rs"         % jaxRsV,
      "com.anjunar" %% "scala-ee-jax-rs-servlet" % jaxRsV
    ),
    scalaJSUseMainModuleInitializer := true,
    Compile / mainClass := Some("com.anjunar.scalaee.orm.conformance.WasmMain"),
    scalaJSLinkerConfig ~= (_.withExperimentalUseWebAssembly(true)
      .withModuleKind(ModuleKind.ESModule)
      .withESFeatures(_.withESVersion(ESVersion.ES2022))
      .withOutputPatterns(OutputPatterns.fromJSFile("%s.mjs"))
      .withWasmFeatures(_.withUseJSPI(true)))
  )

/** Scala.js linked to plain JavaScript (CommonJS) on Node.js: G2's SQLite row through node:sqlite (14.4). */
lazy val conformanceJs = project
  .in(file("conformance-js"))
  .dependsOn(conformance.js(scalaV), sqliteNode.js(scalaV))
  .enablePlugins(ScalaJSPlugin, ScalaEeReflectionPlugin)
  .settings(
    name           := "scala-ee-orm-conformance-js",
    scalaVersion   := scalaV,
    publish / skip := true,
    scalaJSUseMainModuleInitializer := true,
    Compile / mainClass := Some("com.anjunar.scalaee.orm.conformance.JsMain"),
    scalaJSLinkerConfig ~= (_.withModuleKind(ModuleKind.CommonJSModule))
  )

/** G2 over sqlite-wasm (14.5), linked to plain JavaScript as an ES module: on Node.js in memory (conformanceCheck), in a
  * browser's module worker on OPFS (conformance-browser/web/index.html, served from the repository's root, after
  * conformanceBrowserBundle). */
lazy val conformanceBrowser = project
  .in(file("conformance-browser"))
  .dependsOn(conformance.js(scalaV), sqliteBrowser.js(scalaV))
  .enablePlugins(ScalaJSPlugin, ScalaEeReflectionPlugin)
  .settings(
    name           := "scala-ee-orm-conformance-browser",
    scalaVersion   := scalaV,
    publish / skip := true,
    scalaJSUseMainModuleInitializer := true,
    Compile / mainClass := Some("com.anjunar.scalaee.orm.conformance.BrowserMain"),
    scalaJSLinkerConfig ~= (_.withModuleKind(ModuleKind.ESModule)
      .withOutputPatterns(OutputPatterns.fromJSFile("%s.mjs")))
  )

// The browser's copy of conformanceBrowser's module: a browser worker has no import map, so the package's name becomes
// the path of its browser build under /node_modules; target/conformance-browser/main.mjs.
lazy val conformanceBrowserBundle = taskKey[File]("Links conformanceBrowser and writes target/conformance-browser/main.mjs for the browser.")

// AP0 (15): the Order slice against PostgreSQL 19, the laboratory cluster on 127.0.0.1:54329 (docs/ap0/report.md).
// SCALA_EE_ORM_URL overrides the JDBC URL. Not published.
lazy val pocTests = projectMatrix
  .in(file("poc-tests"))
  .withId("pocTests")
  .dependsOn(jdbc, schema, validator, validation, cdi, jsonMapper, servlet, policy, sqliteJdbc, rs, rsJson)
  .enablePlugins(ScalaEeReflectionPlugin, ScalaEeOrmPlugin)
  .settings(
    name                := "scala-ee-orm-poc-tests",
    publish / skip      := true,
    reflectionScope     := ReflectionScope.Annotated,
    libraryDependencies ++= Seq(
      "org.scalameta" %% "munit"                % munitV % Test,
      "com.anjunar"   %% "scala-ee-cdi-runtime" % cdiV   % Test,
      "com.anjunar"   %% "scala-ee-cdi-testkit" % cdiV   % Test,
      "com.anjunar"   %% "scala-ee-servlet"         % servletV % Test,
      "com.anjunar"   %% "scala-ee-servlet-testkit" % servletV % Test,
      "io.agroal"     % "agroal-pool" % "3.2.1" % Test, // WP17: the stack's pool, from the Coursier cache
      "com.anjunar"   %% "scala-ee-jax-rs"          % jaxRsV   % Test,
      "com.anjunar"   %% "scala-ee-jax-rs-servlet"  % jaxRsV   % Test, // F-ORS-1: OrmFilter in front of the REST servlet
      "com.anjunar"   %% "scala-ee-jax-rs-cdi"      % jaxRsV   % Test, // F-C4-12: the ORM's providers as CDI beans
      "com.anjunar"   %% "scala-ee-property-policy-testkit" % propertyV
    ),
    Test / fork         := true,
    run / fork          := true,      // the benchmarks run in a JVM of their own, which can be pinned
    Test / parallelExecution := false,
    // the plugin as it is developed (project/plugins.sbt), over this build's validator, which pocTests depends on; the
    // deliberately broken classes of BadModel.scala are left out, Phase3Suite checks them
    // Property Policy's A-PP3 (policy 11.4; docs/pp4/report.md): a request-scoped PolicySession behind its trait's client proxy
    reflectionProxyShapes ++= Seq(Seq("com.anjunar.scalaee.property.policy.PolicySession")),
    ormManagedDependencies := false,
    ormRoots := Seq("Order", "Customer", "Product", "Manufacturer").map("com.anjunar.scalaee.orm.poc." + _),
    // ormVerify and ormMigrationPreview against the laboratory's test database, which the suites create;
    // SCALA_EE_ORM_VERIFY_URL names another (a SQLite file: jdbc:sqlite:…)
    ormVerifyUrl := Some(sys.env.getOrElse("SCALA_EE_ORM_VERIFY_URL",
      sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/") + "orm_ap0?user=postgres"))
  )
  .jvmPlatform(scalaVersions = Seq(scalaV))

// The pilot of phase 5 (pilot/README.md): the gallery of anjunar-stack on the ORM, a copy; the application is untouched
// (the owner's decision 1, 14.2). Its suite runs against the laboratory (database orm_pilot). Not aggregated, not published.
lazy val pilotGallery = projectMatrix
  .in(file("pilot/gallery"))
  .withId("pilotGallery")
  .dependsOn(jdbc, schema)
  .enablePlugins(ScalaEeReflectionPlugin)
  .settings(
    name                     := "scala-ee-orm-pilot-gallery",
    publish / skip           := true,
    reflectionScope          := ReflectionScope.Annotated,
    libraryDependencies      += "org.scalameta" %% "munit" % munitV % Test,
    Test / fork              := true,
    Test / parallelExecution := false
  )
  .jvmPlatform(scalaVersions = Seq(scalaV))

// The second pilot (A-O7): the user feature of anjunar-stack as a copy (pilot/README.md), like the gallery; not
// aggregated, not published.
lazy val pilotUser = projectMatrix
  .in(file("pilot/user"))
  .withId("pilotUser")
  .dependsOn(jdbc, schema, ddl)
  .enablePlugins(ScalaEeReflectionPlugin)
  .settings(
    name                     := "scala-ee-orm-pilot-user",
    publish / skip           := true,
    reflectionScope          := ReflectionScope.Annotated,
    libraryDependencies      += "org.scalameta" %% "munit" % munitV % Test,
    Test / fork              := true,
    Test / parallelExecution := false
  )
  .jvmPlatform(scalaVersions = Seq(scalaV))

// G3 (15): the ORM against Hibernate 7.4 and hand-written JDBC on the same tables (docs/phase2/report.md, G3). Not part of
// the aggregate, not published; Hibernate comes from the local Coursier cache (the owner's decision 7, 14.2).
lazy val g3Bench = projectMatrix
  .in(file("g3-bench"))
  .withId("g3Bench")
  .dependsOn(pocTests)
  .settings(
    name                := "scala-ee-orm-g3-bench",
    publish / skip      := true,
    libraryDependencies += "org.hibernate.orm" % "hibernate-core" % "7.4.11.Final",
    run / fork          := true
  )
  .jvmPlatform(scalaVersions = Seq(scalaV))

// com.anjunar:sbt-scala-ee-orm (10.4), an sbt 2 plugin: ormValidate and ormVerify. The metabuild compiles the same sources
// (project/plugins.sbt). Not aggregated.
lazy val sbtScalaEeOrm = project
  .in(file("sbt-scala-ee-orm"))
  .enablePlugins(SbtPlugin)
  .settings(
    name := "sbt-scala-ee-orm",
    scalaVersion := releaseScalaVersion,
    Compile / sourceGenerators += Def.task {
      val file = (Compile / sourceManaged).value / "PluginInfo.scala"
      IO.write(
        file,
        s"""package com.anjunar.scalaee.orm.sbt
           |
           |/** Generated by the build: the organisation and version in which the plugin resolves the validator. */
           |private[sbt] object PluginInfo:
           |  val organization: String = "${organization.value}"
           |  val version: String = "${version.value}"
           |""".stripMargin
      )
      Seq(file)
    }.taskValue,
    // 1.1 (WP4): the scripted tests (sbt-scala-ee-orm/src/sbt-test) run the published plugin against the published ORM:
    // `scripted` publishes every module locally first. Each test build gets a private, empty action cache, so that no
    // earlier run's state is restored instead of built; an Ivy home given to this build is passed on.
    scriptedLaunchOpts ++= Seq(
      "-Xmx2g",
      "-Xss4M",
      "-Dplugin.version=" + version.value,
      "-Dscala.version=" + scalaV,
      "-Dreflection.version=" + reflectionV,
      "-Dsbt.global.localcache=" + (target.value / "scripted-action-cache" / System.currentTimeMillis.toString).getAbsolutePath
    ) ++ sys.props.get("sbt.ivy.home").map(home => "-Dsbt.ivy.home=" + home),
    scriptedBufferLog := false,
    scriptedDependencies := Def.uncached {
      val _ = publishLocal.all(ScopeFilter(inAggregates(LocalProject("root"), includeRoot = false))).value
      scriptedDependencies.value
    }
  )

// 1.1 (WP0): the program that runs MiMa and TASTy-MiMa for `apiCheck` (project/ApiCheck.scala), in its own JVM, copied
// from the JSON mapper's J6. TASTy-MiMa reads the TASTy of Scala 3.9 and 3.10 only with tasty-query 1.10.0, whose own
// TASTy needs Scala 3.10 to compile against, so the tool is built with 3.10.1. Not aggregated.
lazy val apiCheckTool = project
  .in(file("api-check/tool"))
  .settings(
    name           := "scala-ee-orm-api-check",
    scalaVersion   := "3.10.1",
    publish / skip := true,
    libraryDependencies ++= Seq(
      "com.typesafe"  %% "mima-core"   % "1.2.1",
      "ch.epfl.scala" %% "tasty-mima"  % "1.4.1",
      "ch.epfl.scala" %% "tasty-query" % "1.10.0"
    )
  )

// The API check's self-test: two versions of one fixture, incompatible in both the class files and the TASTy.
lazy val apiFixtureV1 = project.in(file("api-check/fixtures/v1")).settings(name := "api-fixture-v1", publish / skip := true)
lazy val apiFixtureV2 = project.in(file("api-check/fixtures/v2")).settings(name := "api-fixture-v2", publish / skip := true)

// The published libraries, every row of each. The sbt plug-in is published beside them; it runs in the build.
lazy val libraries = Seq(api, core, jdbc, ddl, sqlite, sqliteJdbc, sqliteNode, sqliteBrowser, schema, validator,
  validation, cdi, jsonMapper, servlet, policy, rs, rsJson, node)

// No run-time reflection: the published JARs, scanned (project/ReflectionScan.scala).
// JDBC has no other way to the driver of a URL whose driver the application chooses.
lazy val reflectionAllowed = Seq(
  ReflectionScan.Allowed("com/anjunar/scalaee/orm/jdbc/JdbcSource$", "java/util/ServiceLoader", "JDBC's own way to its drivers, for a class loader that DriverManager does not see")
)
lazy val reflectionCheck = taskKey[Unit]("Reads the class files of the published JARs, both rows, and fails where one uses reflection at run time.")

lazy val root = project
  .in(file("."))
  .aggregate(libraries.flatMap(_.projectRefs) ++ pocTests.projectRefs*)
  .settings(name := "scala-ee-orm-root", publish / skip := true, conformanceCheck := Def.uncached(conformanceCheckImpl.value),
    reflectionCheck := Def.uncached {
      val conv = fileConverter.value
      val jars = (Compile / packageBin).all(ScopeFilter(inProjects(libraries.flatMap(_.projectRefs)*))).value
      ReflectionScan.run(jars.map(j => conv.toPath(j).toFile), reflectionAllowed, (ThisBuild / baseDirectory).value / "target" / "reflection-scan.txt", streams.value.log)
    },
    // 1.1 (14.7, D1): MiMa and TASTy-MiMa: the self-test, each module of 1.0 against itself and against 1.0.
    ApiCheck.apiCheck := Def.uncached {
      val conv = fileConverter.value
      val log  = streams.value.log
      def files(cp: Classpath): Seq[File] = cp.map(e => conv.toPath(e.data).toFile)
      val tool = files((apiCheckTool / Runtime / fullClasspath).value)
      val _    = (apiFixtureV1 / Compile / compile).value
      val __   = (apiFixtureV2 / Compile / compile).value
      val out  = (ThisBuild / baseDirectory).value / "target" / "api-check"
      // What is not API: api-check/exclusions.txt. The fixture is compared without it, so that the self-test sees every
      // difference.
      val notApi   = ApiCheck.exclusions((ThisBuild / baseDirectory).value / "api-check" / "exclusions.txt")
      val selfTest = ApiCheck.compare(tool, "fixture", (apiFixtureV1 / Compile / classDirectory).value,
        (apiFixtureV2 / Compile / classDirectory).value, files((apiFixtureV1 / Compile / dependencyClasspath).value), Nil, out, log)
      val modules = Seq(
        ("api", (api.jvm(scalaV) / Compile / compile).value, (api.jvm(scalaV) / Compile / classDirectory).value,
          files((api.jvm(scalaV) / Compile / dependencyClasspath).value), (api.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq),
        ("core", (core.jvm(scalaV) / Compile / compile).value, (core.jvm(scalaV) / Compile / classDirectory).value,
          files((core.jvm(scalaV) / Compile / dependencyClasspath).value), (core.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq),
        ("jdbc", (jdbc.jvm(scalaV) / Compile / compile).value, (jdbc.jvm(scalaV) / Compile / classDirectory).value,
          files((jdbc.jvm(scalaV) / Compile / dependencyClasspath).value), (jdbc.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq),
        ("schema", (schema.jvm(scalaV) / Compile / compile).value, (schema.jvm(scalaV) / Compile / classDirectory).value,
          files((schema.jvm(scalaV) / Compile / dependencyClasspath).value), (schema.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq),
        ("validator", (validator.jvm(scalaV) / Compile / compile).value, (validator.jvm(scalaV) / Compile / classDirectory).value,
          files((validator.jvm(scalaV) / Compile / dependencyClasspath).value), (validator.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq),
        ("validation", (validation.jvm(scalaV) / Compile / compile).value, (validation.jvm(scalaV) / Compile / classDirectory).value,
          files((validation.jvm(scalaV) / Compile / dependencyClasspath).value), (validation.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq),
        ("cdi", (cdi.jvm(scalaV) / Compile / compile).value, (cdi.jvm(scalaV) / Compile / classDirectory).value,
          files((cdi.jvm(scalaV) / Compile / dependencyClasspath).value), (cdi.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq),
        ("json-mapper", (jsonMapper.jvm(scalaV) / Compile / compile).value, (jsonMapper.jvm(scalaV) / Compile / classDirectory).value,
          files((jsonMapper.jvm(scalaV) / Compile / dependencyClasspath).value), (jsonMapper.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq),
        ("servlet", (servlet.jvm(scalaV) / Compile / compile).value, (servlet.jvm(scalaV) / Compile / classDirectory).value,
          files((servlet.jvm(scalaV) / Compile / dependencyClasspath).value), (servlet.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq),
        ("policy", (policy.jvm(scalaV) / Compile / compile).value, (policy.jvm(scalaV) / Compile / classDirectory).value,
          files((policy.jvm(scalaV) / Compile / dependencyClasspath).value), (policy.jvm(scalaV) / mimaPreviousClassfiles).value.values.toSeq)
      )
      val same     = modules.map { case (n, _, dir, cp, _) => ApiCheck.compare(tool, s"$n-itself", dir, dir, cp, notApi, out, log) }
      // A released JAR without what Reflection's plug-in generates (ApiCheck.withoutGenerated).
      val released = modules.flatMap { case (n, _, dir, cp, prev) =>
        prev.map(f => ApiCheck.compare(tool, s"$n-1.0", ApiCheck.withoutGenerated(f, out / "baseline" / n), dir, cp, notApi, out, log))
      }
      ApiCheck.report(selfTest, same, released, notApi, scalaVersion.value, out, log)
    },
    conformanceBrowserBundle := Def.uncached {
      val _   = (conformanceBrowser / Compile / fastLinkJS).value
      val dir = (conformanceBrowser / Compile / fastLinkJS / scalaJSLinkerOutputDirectory).value
      val out = (ThisBuild / baseDirectory).value / "target" / "conformance-browser"
      IO.createDirectory(out)
      for (f <- IO.listFiles(dir) if f.getName.endsWith(".mjs") || f.getName.endsWith(".map"))
        IO.write(out / f.getName, IO.read(f).replace("\"@sqlite.org/sqlite-wasm\"", "\"/node_modules/@sqlite.org/sqlite-wasm/dist/index.mjs\""))
      out / "main.mjs"
    })

// G2 (15, docs/phase4/report.md): the conformance program on HotSpot, in a native image and on Node.js linked to
// WebAssembly with JSPI, each compared with conformance/golden.txt (lines a runtime adds for itself, `wasm:`, apart).
// The laboratory must run; the database orm_conf is created anew by the program. Not aggregated.
lazy val conformanceCheck = taskKey[Unit]("G2: the conformance program on HotSpot, a native image and Node.js on WebAssembly, compared with conformance/golden.txt.")
lazy val conformanceNativeImage = settingKey[Boolean]("Whether conformanceCheck also builds and runs a native image (minutes).")

ThisBuild / conformanceNativeImage := sys.env.get("SCALA_EE_ORM_NATIVE").forall(_ != "0")

// Defined on the root only (below), so that the aggregate does not run it once per module.
lazy val conformanceCheckImpl = Def.task {
  import scala.sys.process.*
  val log    = streams.value.log
  val conv   = fileConverter.value
  val cp     = (conformanceJvm / Runtime / fullClasspath).value.map(a => conv.toPath(a.data).toFile.getAbsolutePath).mkString(java.io.File.pathSeparator)
  val _      = (conformanceWasm / Compile / fastLinkJS).value
  val wasm   = (conformanceWasm / Compile / fastLinkJS / scalaJSLinkerOutputDirectory).value / "main.mjs"
  val _js    = (conformanceJs / Compile / fastLinkJS).value
  val plainJs = (conformanceJs / Compile / fastLinkJS / scalaJSLinkerOutputDirectory).value / "main.js"
  val _bw    = (conformanceBrowser / Compile / fastLinkJS).value
  val browserJs = (conformanceBrowser / Compile / fastLinkJS / scalaJSLinkerOutputDirectory).value / "main.mjs"
  val root   = (ThisBuild / baseDirectory).value
  val out    = root / "target" / "conformance"
  IO.createDirectory(out)
  val golden = IO.readLines(root / "conformance" / "golden.txt").filter(_.nonEmpty)
  // SQLite's row (14.4): its own golden file, the statement counts of a save in steps differ from PostgreSQL's
  val goldenSqliteFile = root / "conformance" / "golden-sqlite.txt"
  val goldenSqlite = if (goldenSqliteFile.exists) IO.readLines(goldenSqliteFile).filter(_.nonEmpty) else Nil
  def goldenOf(label: String) = if (label.endsWith("sqlite")) goldenSqlite else golden
  val server = sys.env.getOrElse("SCALA_EE_ORM_HOST", "127.0.0.1:54329")
  def q(a: String) = "\"" + a.replace("\\", "\\\\") + "\""
  def exec(label: String, cmd: Seq[String]): Seq[String] = {
    val lines = scala.collection.mutable.ArrayBuffer.empty[String]
    def heard(l: String): Unit = lines.synchronized(lines += l) // two threads: one for each stream of the process
    val code  = Process(cmd, out).!(ProcessLogger(heard(_), heard(_)))
    IO.writeLines(out / s"$label.txt", lines.toSeq)
    log.info(s"[conformance] $label: exit $code, ${lines.size} lines")
    if (code != 0) lines += s"exit code $code"
    lines.toSeq
  }
  val javaExe = file(sys.props("java.home")) / "bin" / "java"
  val argFile = out / "java.args"
  IO.write(argFile, Seq("-Dstdout.encoding=UTF-8", "-cp", cp, "com.anjunar.scalaee.orm.conformance.JvmMain",
    s"jdbc:postgresql://$server/orm_conf?user=postgres").map(q).mkString("\n"))
  val runs = scala.collection.mutable.ArrayBuffer.empty[(String, Seq[String])]
  runs += "jvm" -> exec("jvm", Seq(javaExe.getAbsolutePath, "@" + argFile.getAbsolutePath))
  runs += "wasm" -> exec("wasm", Seq("node", wasm.getAbsolutePath, s"postgres://postgres@$server/orm_conf"))
  val sqliteJvmArgs = out / "java-sqlite.args"
  IO.write(sqliteJvmArgs, Seq("-Dstdout.encoding=UTF-8", "-cp", cp, "com.anjunar.scalaee.orm.conformance.JvmMain",
    "jdbc:sqlite:" + (out / "orm_conf_jvm.db").getAbsolutePath).map(q).mkString("\n"))
  runs += "jvm-sqlite" -> exec("jvm-sqlite", Seq(javaExe.getAbsolutePath, "@" + sqliteJvmArgs.getAbsolutePath))
  runs += "node-sqlite" -> exec("node-sqlite", Seq("node", plainJs.getAbsolutePath, (out / "orm_conf_node.db").getAbsolutePath))
  runs += "node-wasm-sqlite" -> exec("node-wasm-sqlite", Seq("node", browserJs.getAbsolutePath))
  if (conformanceNativeImage.value) {
    val ni     = file(sys.props("java.home")) / "bin" / (if (scala.util.Properties.isWin) "native-image.cmd" else "native-image")
    val exe    = out / "orm-conformance"
    val niArgs = out / "native-image.args"
    IO.write(niArgs, Seq("--no-fallback", "-cp", cp, "com.anjunar.scalaee.orm.conformance.JvmMain", "-o", exe.getAbsolutePath).map(q).mkString("\n"))
    val t0   = System.nanoTime()
    val code = exec("native-image-build", Seq(ni.getAbsolutePath, "@" + niArgs.getAbsolutePath))
    log.info(s"[conformance] native-image build in ${(System.nanoTime() - t0) / 1000000} ms")
    val binary = if (scala.util.Properties.isWin) file(exe.getAbsolutePath + ".exe") else exe
    if (!binary.exists) sys.error(s"conformance: native-image failed; see ${out / "native-image-build.txt"}")
    runs += "native-image" -> exec("native-image", Seq(binary.getAbsolutePath, s"jdbc:postgresql://$server/orm_conf?user=postgres"))
    runs += "native-image-sqlite" -> exec("native-image-sqlite", Seq(binary.getAbsolutePath, "jdbc:sqlite:" + (out / "orm_conf_native.db").getAbsolutePath))
  }
  var failures = 0
  val summary  = scala.collection.mutable.ArrayBuffer.empty[String]
  if (goldenSqlite.isEmpty) { failures += 1; summary += s"sqlite: no conformance/golden-sqlite.txt; the JVM's output is in ${out / "jvm-sqlite.txt"}" }
  for ((label, lines) <- runs) {
    val golden = goldenOf(label)
    val shared = lines.filterNot(_.startsWith("wasm:")).filter(l => golden.exists(g => l.takeWhile(_ != ':') == g.takeWhile(_ != ':')) || l.contains("FAILED") || l.startsWith("exit code"))
    val diff   = (shared.diff(golden) ++ golden.diff(shared)).distinct
    if (diff.isEmpty) summary += s"$label: ${shared.size} lines equal to golden.txt"
    else { failures += 1; summary += s"$label: DIFFERS"; diff.foreach(d => summary += s"  $d") }
    lines.filter(_.startsWith("wasm:")).foreach(l => summary += s"$label: $l")
    if (label == "wasm" && !lines.exists(_.startsWith("wasm: two interleaved turns, results equal true, the second started before the first ended true"))) {
      failures += 1; summary += "wasm: the interleaved turns did not both suspend"
    }
    // 1.1, WP5 (P4-F1): the same through the web stack, Servlet's direct style, the ORM's filter and CDI's CurrentSession
    if (label == "wasm" && !lines.exists(_ == "wasm: two interleaved requests through Servlet's direct style, the ORM's filter and CDI's CurrentSession: results equal true, read-only true unit true same true, the second started before the first ended true, every request suspended true")) {
      failures += 1; summary += "wasm: the interleaved requests through the web stack failed"
    }
    // the REST entry alone: the provider's own registration with spi.Waits, once
    if (label == "wasm" && !lines.exists(_ == "wasm: two interleaved requests through Servlet's direct style, JAX-RS's servlet and the ORM's REST provider without the filter and CDI's CurrentSession: results equal true, read-only true unit true same true, the second started before the first ended true, every request suspended true, registered once true after none true")) {
      failures += 1; summary += "wasm: the interleaved requests through the REST entry alone failed"
    }
    // a database's restart: node-postgres tells of a lost connection by an event that ends the process if nobody hears it
    if (label == "wasm" && !lines.exists(_ == "wasm: connections the database ended: after an idle one the next works true, a leased one's statement fails with 08006, then the next works true")) {
      failures += 1; summary += "wasm: the program did not outlive connections that the database ended"
    }
    // the server's own time-out of a transaction, whose statements depend on its version (1.2)
    if (label == "wasm" && !lines.exists(_ == "wasm: a statement past its transaction's time-out is ended by the server true, then the next works true")) {
      failures += 1; summary += "wasm: the server did not end a statement past its transaction's time-out"
    }
  }
  summary += (if (failures == 0) "result: PASS" else s"result: FAIL ($failures)")
  IO.writeLines(out / "summary.txt", summary.toSeq)
  summary.foreach(l => log.info("[conformance] " + l))
  if (failures > 0) sys.error(s"conformance check failed; see ${out / "summary.txt"}")
}
