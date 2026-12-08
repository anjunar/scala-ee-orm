package com.anjunar.scalaee.orm.sbt

import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import sbt.*
import sbt.Keys.*
import xsbti.HashedVirtualFileRef

/** Scala EE ORM's sbt plugin (architecture document 10.4), published as `com.anjunar:sbt-scala-ee-orm`. A module whose
  * run-time class path holds the mapped classes enables it; it adds `scala-ee-orm-validator` in a configuration of its
  * own, never on the application's class path, and three tasks, the first two built like Scala EE CDI's `cdiValidate`:
  *
  *   - `ormValidate`: a forked JVM over the module's run-time class path builds the mapping of every root class
  *     Reflection's registry describes (or of `ormRoots`), derives the schema and renders every statement. No database.
  *   - `ormVerify`: the same, then every statement of every root prepared against the database at `ormVerifyUrl`
  *     (`PREPARE`, nothing runs) and the schema compared with the database's.
  *   - `ormMigrationPreview`: what the ORM DDL manager (14.6) would do on the database at `ormVerifyUrl`, PostgreSQL or
  *     SQLite (`jdbc:sqlite:…`): its status, changes, statements and blockers, read without a lock and without a change.
  *     It knows no approvals, backfills or hooks of the application's code, and fails only if the history is broken.
  *
  * Each logs the findings with their stable codes (ORM001 …) and fails if there is any. `ormValidateOn` names the tasks
  * that run `ormValidate` first (none by default; `test` or `package` for an application module).
  */
object ScalaEeOrmPlugin extends AutoPlugin:

  override def trigger = noTrigger

  object autoImport:
    val ormValidate = taskKey[Vector[String]]("Validates the mapping in a forked JVM (10.4): no database; fails on any finding.")
    val ormVerify = taskKey[Vector[String]](
      "ormValidate, then every statement of every root prepared against ormVerifyUrl and the schema compared (10.4)."
    )
    val ormVerifyUrl = settingKey[Option[String]]("The JDBC URL of ormVerify and ormMigrationPreview; SCALA_EE_ORM_URL by default.")
    val ormMigrationPreview = taskKey[Vector[String]](
      "What the ORM DDL manager would do on ormVerifyUrl (14.6): status, changes, statements, blockers; changes nothing."
    )
    val ormRoots = settingKey[Seq[String]](
      "The root classes to check, by full name; empty: every concrete Root class Reflection's registry describes."
    )
    val ormValidateOn = settingKey[Set[String]]("Tasks that run ormValidate first: test, package (none by default).")

    // Resolution of the validator.
    val ormVersion = settingKey[String]("Version of scala-ee-orm-validator; the plugin's own by default.")
    val ormManagedDependencies =
      settingKey[Boolean]("Resolve scala-ee-orm-validator in OrmTool (default true; false for a build that compiles the ORM itself).")
    val ormValidatorClasspath =
      taskKey[Seq[HashedVirtualFileRef]]("The class path of scala-ee-orm-validator: resolved in OrmTool, or set by the build.")

    /** The configuration the validator is resolved in; never on a class path of the application. */
    val OrmTool = config("orm-tool").hide

  import autoImport.*

  override def projectSettings: Seq[Setting[?]] = Seq(
    ivyConfigurations += OrmTool,
    ormVersion             := PluginInfo.version,
    ormManagedDependencies := true,
    ormRoots               := Nil,
    ormValidateOn          := Set.empty,
    ormVerifyUrl           := sys.env.get("SCALA_EE_ORM_URL").filter(_.nonEmpty),
    libraryDependencies ++= {
      // The validator runs on the JVM: `_3`, not `%%`.
      if ormManagedDependencies.value then Seq(PluginInfo.organization % "scala-ee-orm-validator_3" % ormVersion.value % OrmTool)
      else Nil
    },
    ormValidatorClasspath := Def.uncached {
      if !ormManagedDependencies.value then Seq.empty[HashedVirtualFileRef]
      else Classpaths.managedJars(OrmTool, classpathTypes.value, update.value, fileConverter.value).map(_.data).toVector
    },
    ormValidate := Def.uncached {
      val c  = fileConverter.value
      val cp = ((Runtime / fullClasspath).value.map(_.data) ++ ormValidatorClasspath.value).map(c.toPath).distinct
      OrmValidatorRunner.check("ormValidate", name.value, cp, "validate" +: ormRoots.value, streams.value.log)
    },
    ormVerify := Def.uncached {
      val url = ormVerifyUrl.value.getOrElse(
        throw new MessageOnlyException("ormVerify needs a database: set ormVerifyUrl or SCALA_EE_ORM_URL to a JDBC URL"))
      val c  = fileConverter.value
      val cp = ((Runtime / fullClasspath).value.map(_.data) ++ ormValidatorClasspath.value).map(c.toPath).distinct
      OrmValidatorRunner.check("ormVerify", name.value, cp, Seq("verify", url) ++ ormRoots.value, streams.value.log)
    },
    ormMigrationPreview := Def.uncached {
      val url = ormVerifyUrl.value.getOrElse(
        throw new MessageOnlyException("ormMigrationPreview needs a database: set ormVerifyUrl or SCALA_EE_ORM_URL to a JDBC URL"))
      val c  = fileConverter.value
      val cp = ((Runtime / fullClasspath).value.map(_.data) ++ ormValidatorClasspath.value).map(c.toPath).distinct
      OrmValidatorRunner.check("ormMigrationPreview", name.value, cp, Seq("preview", url) ++ ormRoots.value, streams.value.log)
    },
    Test / test := (Test / test).dependsOn(validateBefore("test")).evaluated,
    Compile / Keys.`package` := Def.uncached((Compile / Keys.`package`).dependsOn(validateBefore("package")).value)
  )

  private def validateBefore(task: String): Def.Initialize[Task[Unit]] = Def.taskDyn {
    if ormValidateOn.value.contains(task) then Def.task { val _ = ormValidate.value }
    else Def.task(())
  }

/** Runs the validator's `Main` in a forked JVM; a Java argument file avoids the Windows command-line length limit. */
object OrmValidatorRunner:

  final val MainClass = "com.anjunar.scalaee.orm.validator.Main"

  def run(classpath: Seq[Path], args: Seq[String]): (Int, Vector[String]) =
    val javaExe = Path.of(sys.props("java.home"), "bin", "java").toString
    def q(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    val argFile = Files.createTempFile("orm-validate", ".args")
    try
      val lines = Seq("-Dstdout.encoding=UTF-8", "-cp", classpath.mkString(java.io.File.pathSeparator), MainClass) ++ args
      Files.write(argFile, lines.map(q).asJava)
      val proc = new ProcessBuilder(javaExe, "@" + argFile.toString).redirectErrorStream(true).start()
      val out  = new String(proc.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
      val code = proc.waitFor()
      (code, out.linesIterator.filterNot(_.startsWith("WARNING")).toVector)
    finally Files.deleteIfExists(argFile)

  /** Runs, logs each finding as an error and the rest as info, and fails if the validator exited with anything but 0. */
  def check(task: String, module: String, classpath: Seq[Path], args: Seq[String], log: Logger): Vector[String] =
    val t0            = System.nanoTime()
    val (code, lines) = run(classpath, args)
    log.info(s"$task[$module]: forked JVM in ${(System.nanoTime() - t0) / 1000000} ms, exit $code")
    for l <- lines do if l.startsWith("[ORM") then log.error(l) else log.info(l)
    if code != 0 then
      val findings = lines.filter(_.startsWith("[ORM"))
      throw new MessageOnlyException(
        s"$task failed for $module: ${findings.size} finding(s)" + findings.map("\n  " + _).mkString +
          (if findings.isEmpty then lines.takeRight(5).map("\n  " + _).mkString else "")
      )
    lines
