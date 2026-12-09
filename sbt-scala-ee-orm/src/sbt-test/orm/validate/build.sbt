import com.anjunar.scalaee.orm.sbt.OrmValidatorRunner

// The published plugin over the published ORM (1.1, WP4): a module that passes, one with findings, and the migration
// preview with the application's MigrationSettings on a SQLite file.
ThisBuild / scalaVersion := sys.props("scala.version")

lazy val model = Seq(
  reflectionScope := ReflectionScope.Annotated,
  libraryDependencies += "com.anjunar" %% "scala-ee-orm-core" % sys.props("plugin.version")
)

lazy val root = project
  .in(file("."))
  .enablePlugins(ScalaEeReflectionPlugin, ScalaEeOrmPlugin)
  .settings(model)
  .settings(
    libraryDependencies += "com.anjunar" %% "scala-ee-orm-ddl" % sys.props("plugin.version"),
    ormMigrationSettings := Some("app.Migrations"),
    ormVerifyUrl := Some("jdbc:sqlite:" + (baseDirectory.value / "target" / "preview.db").getAbsolutePath.replace('\\', '/'))
  )

lazy val bad = project
  .enablePlugins(ScalaEeReflectionPlugin, ScalaEeOrmPlugin)
  .settings(model)

TaskKey[Unit]("checkPreview") := {
  val lines = ormMigrationPreview.value
  if !lines.exists(_.contains("migration preview of 1 root class(es) on SQLite")) then sys.error(lines.mkString("\n"))
}

// ormValidate fails on findings; the runner's lines show each with the position of what it names.
TaskKey[Unit]("checkPositions") := {
  val c  = fileConverter.value
  val cp = ((bad / Runtime / fullClasspath).value.map(_.data) ++ (bad / ormValidatorClasspath).value).map(c.toPath).distinct
  val (code, lines) = OrmValidatorRunner.run(cp, Seq("validate"))
  val wanted = """\[ORM003\] Batch\.parts: .* \(.*Bad\.scala:7:\d+\)"""
  if code != 1 || !lines.exists(_.matches(wanted)) then sys.error(s"exit $code\n" + lines.mkString("\n"))
}