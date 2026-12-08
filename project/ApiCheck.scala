import java.nio.charset.StandardCharsets.UTF_8

import scala.sys.process.*

import sbt.*
import sbt.util.Logger

/** The API check of 1.1 (docs/ARCHITECTURE.md 14.7, D1; WP0): 1.1 against 1.0. Copied from Scala EE JSON Mapper's J6
  * (its project/ApiCheck.scala, itself Scala EE Property's phase 5 check): MiMa and TASTy-MiMa, run by the program
  * `api-check/tool` in its own JVM (TASTy-MiMa has no sbt 2 plug-in; see `ApiCheckMain`).
  *
  *   1. Self-test: two versions of a fixture (`api-check/fixtures/v1`, `v2`) whose differences break both binary and
  *      TASTy compatibility; each tool must report at least one problem.
  *   2. The JVM row of every module published in 1.0 against itself: no problem, which shows that both tools read the
  *      class files and the TASTy of this Scala version.
  *   3. The same rows against 1.0 (resolved by MiMa's plug-in, `mimaPreviousArtifacts`): no problem allowed. 1.0 is
  *      `1.0.0-SNAPSHOT`, the `publishLocal` of the branch `1.0.x`, until the owner releases 1.0.0; then
  *      `SCALA_EE_API_BASELINE=1.0.0`, or this default changed. Only on the Scala version releases are built with
  *      (`releaseScalaVersion`): another compiler writes other Java generic signatures for the same declarations, which
  *      MiMa reports although linking is unaffected (Property's phase 5 review, F4). `SCALA_EE_API_BASELINE` is read when
  *      sbt starts: a running sbt server keeps the value it started with.
  */
object ApiCheck {
  @transient val apiCheck = taskKey[Unit]("1.1 (WP0, D1): MiMa and TASTy-MiMa (self-test, the published modules against themselves, against the 1.0 baseline)")

  /** The 1.0 the API is compared with: `SCALA_EE_API_BASELINE`, by default the `1.0.x` branch's `publishLocal`. */
  val baseline: Option[String] = Some(sys.env.get("SCALA_EE_API_BASELINE").map(_.trim).filter(_.nonEmpty).getOrElse("1.0.0-SNAPSHOT"))

  /** The Scala version releases are built with: the LTS, the build's default (build.sbt). */
  val releaseScalaVersion = "3.9.0"

  /** The release to compare with on this Scala version: the baseline, on the release's Scala version only. */
  def releaseFor(scalaVersion: String): Option[String] = baseline.filter(_ => scalaVersion == releaseScalaVersion)

  final case class Result(label: String, mima: Int, tastyMiMa: Int, lines: Seq[String])

  /** A released JAR as the old entry: unpacked into `dir` without what Scala EE Reflection's plug-in generates, its
    * `$$Reflection` classes and the module class under `reflection/generated`. They are not API (nothing refers to them
    * by name), the class directory the JAR is compared with has none of them (they are compiled into `reflect-classes`),
    * and the JAR leaves their TASTy files out (Reflection's Q-18), on which MiMa stops with a `NoSuchFileException`.
    * Found by Scala EE Servlet (its S7) and copied from its project/ApiCheck.scala; reproduced here with the local
    * 1.0.0-SNAPSHOT as the baseline (docs/j7/report.md, section 8).
    */
  def withoutGenerated(jar: File, dir: File): File = {
    IO.delete(dir)
    IO.unzip(jar, dir, new SimpleFilter(name => !name.contains("$$Reflection") && !name.startsWith("com/anjunar/scalaee/reflection/generated/")))
    dir
  }

  /** The rules of `api-check/exclusions.txt` as the tool's options: what is not API (the internal package, members that
    * are `private[orm]` or narrower in Scala and public in the class files).
    */
  def exclusions(file: File): Seq[String] =
    IO.readLines(file).map(_.trim).filter(l => l.nonEmpty && !l.startsWith("#")).map { l =>
      l.split("\\s+", 2) match {
        case Array("exclude", r)         => s"--exclude=$r"
        case Array("api", r)             => s"--api=$r"
        case Array("private-package", p) => s"--private-package=$p"
        case _                           => sys.error(s"api check: unknown rule in $file: $l")
      }
    }

  /** Runs both tools on `oldEntry` and `newEntry`, both compiled against `classpath`. */
  def compare(tool: Seq[File], label: String, oldEntry: File, newEntry: File, classpath: Seq[File], options: Seq[String],
              out: File, log: Logger): Result = {
    IO.createDirectory(out)
    val javaExe = file(sys.props("java.home")) / "bin" / "java"
    val argFile = out / s"$label.args"
    val args    = Seq("-cp", tool.map(_.getAbsolutePath).mkString(java.io.File.pathSeparator), "com.anjunar.scalaee.orm.apicheck.ApiCheckMain",
      label, oldEntry.getAbsolutePath, newEntry.getAbsolutePath) ++ options ++ classpath.map(_.getAbsolutePath)
    IO.write(argFile, args.map(a => "\"" + a.replace("\\", "\\\\") + "\"").mkString("\n"))
    val text = new StringBuilder
    val code = Process(Seq(javaExe.getAbsolutePath, "@" + argFile.getAbsolutePath)).!(ProcessLogger(l => text ++= l ++= "\n", l => text ++= l ++= "\n"))
    val lines = text.toString.linesIterator.toVector
    if (code != 0) sys.error(s"api check: $label exited with $code:\n${lines.mkString("\n")}")
    def count(name: String): Int = lines.collectFirst {
      case l if l.startsWith(s"$name $label: ") => l.stripPrefix(s"$name $label: ").takeWhile(_.isDigit).toInt
    }.getOrElse(sys.error(s"api check: no result of $name for $label:\n${lines.mkString("\n")}"))
    val result = Result(label, count("mima"), count("tasty-mima"), lines.filterNot(_.startsWith("WARNING:")))
    log.info(s"[api] $label: MiMa ${result.mima}, TASTy-MiMa ${result.tastyMiMa} problem(s)")
    result
  }

  /** Writes the report and fails unless every expectation holds. */
  def report(selfTest: Result, same: Seq[Result], released: Seq[Result], options: Seq[String], scalaVersion: String,
             out: File, log: Logger): Unit = {
    val failures = Seq.newBuilder[String]
    if (selfTest.mima == 0) failures += "self-test: MiMa found no problem between the fixture versions"
    if (selfTest.tastyMiMa == 0) failures += "self-test: TASTy-MiMa found no problem between the fixture versions"
    for (r <- same ++ released if r.mima + r.tastyMiMa > 0) failures += s"${r.label}: ${r.mima} binary and ${r.tastyMiMa} TASTy problem(s)"
    val baselineLine = baseline match {
      case Some(v) if scalaVersion == releaseScalaVersion => s"baseline: the published release $v (SCALA_EE_API_BASELINE)"
      case Some(v) =>
        s"baseline: the published release $v (SCALA_EE_API_BASELINE), not compared on Scala $scalaVersion: releases are " +
          s"built with $releaseScalaVersion, and another compiler writes other generic signatures (Property's phase 5 review, F4)"
      case None    => "baseline: none; no 1.0 to compare with, so only the self-test and the comparison with itself ran"
    }
    val failed = failures.result()
    val text = (Seq(
      "API check (docs/ARCHITECTURE.md 14.7, D1): MiMa (mima-core 1.2.1) and TASTy-MiMa (1.4.1 with tasty-query 1.10.0)",
      baselineLine + " (the JVM row of every module published in 1.0)",
      s"not API (api-check/exclusions.txt): ${options.mkString(" ")}",
      "",
      "Self-test (at least one problem from each tool expected):"
    ) ++ selfTest.lines ++ Seq("", "The API against itself (none expected):") ++ same.flatMap(_.lines) ++
      (if (released.isEmpty) Nil else Seq("", "The API against the baseline (none allowed):") ++ released.flatMap(_.lines)) ++
      Seq("", if (failed.isEmpty) "result: PASS" else failed.map("FAIL " + _).mkString("\n") + "\nresult: FAIL")).mkString("\n") + "\n"
    IO.write(out / "summary.txt", text, UTF_8)
    log.info(s"[api] result: ${if (failed.isEmpty) "PASS" else "FAIL"}; ${out / "summary.txt"}")
    if (failed.nonEmpty) sys.error(failed.mkString("; "))
  }
}
