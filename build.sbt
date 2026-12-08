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
// The siblings come from the local Ivy repository (1.0.0-SNAPSHOT, Reflection 1.0.0) until the family is on Maven
// Central. PostgreSQL 19 is the baseline (Q-O4).
//
// The Scala Next axis: SCALA_EE_SCALA_VERSION, read when the build is loaded, sets the Scala version of the whole
// build, as in the siblings. Default: 3.9.0 (LTS).

import com.jsuereth.sbtpgp.PgpKeys.gpgCommand

lazy val releaseScalaVersion = "3.9.0"

lazy val scalaV: String =
  sys.env.get("SCALA_EE_SCALA_VERSION").map(_.trim).filter(_.nonEmpty).getOrElse(releaseScalaVersion)

ThisBuild / organization         := "com.anjunar"
ThisBuild / organizationName     := "Anjunar"
ThisBuild / organizationHomepage := Some(uri("https://github.com/anjunar"))
// The metadata of the published POMs, as in the siblings: MIT, the owner's choice for every member of the family
// (2026-12-05). No e-mail address is published.
ThisBuild / description   := "Scala EE ORM: aggregates of property-based Scala 3 classes on PostgreSQL, one statement per operation."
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
Global / gpgCommand := {
  val windowsDefault = file("C:/Program Files/GnuPG/bin/gpg.exe")
  sys.env.get("GPG_COMMAND")
    .orElse(if (windowsDefault.exists()) Some(windowsDefault.getAbsolutePath) else None)
    .getOrElse("gpg")
}
ThisBuild / versionScheme := Some("early-semver")
ThisBuild / scalaVersion  := scalaV
ThisBuild / scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked")

lazy val propertyV   = "1.0.0-SNAPSHOT"
lazy val reflectionV = "1.0.0"
lazy val jsonV       = "1.0.0-SNAPSHOT"
lazy val munitV      = "1.2.0"
lazy val pgJdbcV     = "42.7.13"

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
  .jvmPlatform(scalaVersions = Seq(scalaV))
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
  .jvmPlatform(scalaVersions = Seq(scalaV))
  .jsPlatform(scalaVersions = Seq(scalaV))

// The connection source over pgJDBC (JVM).
lazy val jdbc = projectMatrix
  .in(file("jdbc"))
  .withId("jdbc")
  .dependsOn(core)
  .settings(
    name                := "scala-ee-orm-jdbc",
    libraryDependencies += "org.postgresql" % "postgresql" % pgJdbcV
  )
  .jvmPlatform(scalaVersions = Seq(scalaV))

// The schema module (9): comparison with the database, `validate`, `apply-safe`, `plan`. The derivation itself is in the
// core (`core.Schema`), which the laboratory and the tests use.
lazy val schema = projectMatrix
  .in(file("schema"))
  .withId("schema")
  .dependsOn(core)
  .settings(name := "scala-ee-orm-schema")
  .jvmPlatform(scalaVersions = Seq(scalaV))

// The build-time checks (10.4): `ormValidate` without a database, `ormVerify` with one. The sbt plugin runs its `Main` in a
// forked JVM over the application's class path.
lazy val validator = projectMatrix
  .in(file("validator"))
  .withId("validator")
  .dependsOn(jdbc, schema)
  .settings(name := "scala-ee-orm-validator")
  .jvmPlatform(scalaVersions = Seq(scalaV))

// AP0 (15): the Order slice against PostgreSQL 19, the laboratory cluster on 127.0.0.1:54329 (docs/ap0/report.md).
// SCALA_EE_ORM_URL overrides the JDBC URL. Not published.
lazy val pocTests = projectMatrix
  .in(file("poc-tests"))
  .withId("pocTests")
  .dependsOn(jdbc, schema, validator)
  .enablePlugins(ScalaEeReflectionPlugin, ScalaEeOrmPlugin)
  .settings(
    name                := "scala-ee-orm-poc-tests",
    publish / skip      := true,
    reflectionScope     := ReflectionScope.Annotated,
    libraryDependencies += "org.scalameta" %% "munit" % munitV % Test,
    Test / fork         := true,
    run / fork          := true,      // the benchmarks run in a JVM of their own, which can be pinned
    Test / parallelExecution := false,
    // the plugin as it is developed (project/plugins.sbt), over this build's validator, which pocTests depends on; the
    // deliberately broken classes of BadModel.scala are left out, Phase3Suite checks them
    ormManagedDependencies := false,
    ormRoots := Seq("Order", "Customer", "Product", "Manufacturer").map("com.anjunar.scalaee.orm.poc." + _),
    // ormVerify against the laboratory's test database, which the suites create
    ormVerifyUrl := Some(sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/") + "orm_ap0?user=postgres")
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
    }.taskValue
  )

lazy val root = project
  .in(file("."))
  .aggregate(api.projectRefs ++ core.projectRefs ++ jdbc.projectRefs ++ schema.projectRefs ++ validator.projectRefs ++ pocTests.projectRefs*)
  .settings(name := "scala-ee-orm-root", publish / skip := true)
