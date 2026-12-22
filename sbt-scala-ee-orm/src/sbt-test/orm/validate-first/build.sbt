// ormValidate before the tests, run and package without a setting (1.2), on the JVM and on Scala.js. The program and the
// test leave a file, so that the script sees that neither ran after a finding.
ThisBuild / scalaVersion := sys.props("scala.version")

lazy val app = projectMatrix
  .in(file("app"))
  .enablePlugins(ScalaEeReflectionPlugin, ScalaEeOrmPlugin)
  .settings(
    reflectionScope := ReflectionScope.Annotated,
    libraryDependencies += "com.anjunar" %% "scala-ee-orm-core" % sys.props("plugin.version")
  )
  .jvmPlatform(
    scalaVersions = Seq(sys.props("scala.version")),
    settings = Seq(libraryDependencies += "org.scalameta" %% "munit" % "1.2.0" % Test)
  )
  .jsPlatform(
    scalaVersions = Seq(sys.props("scala.version")),
    settings = Seq(scalaJSUseMainModuleInitializer := true, Test / sources := Nil)
  )

// The validator replaced by a program that counts its runs in the file `runs`: the second ormValidate starts none.
lazy val counting = project

lazy val counted = project
  .enablePlugins(ScalaEeReflectionPlugin, ScalaEeOrmPlugin)
  .settings(
    ormManagedDependencies := false,
    ormValidatorClasspath  := Def.uncached((counting / Runtime / fullClasspath).value.map(_.data))
  )

TaskKey[Unit]("checkOneRun") := Def.uncached {
  val runs = IO.readLines((ThisBuild / baseDirectory).value / "runs")
  if runs.size != 1 then sys.error(s"${runs.size} runs of the validator")
}
