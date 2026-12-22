import java.util.zip.ZipFile

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import sbt.*
import sbt.util.Logger

/** The scan behind the promise that the library uses no reflection at run time: it reads every class file of the
  * published JARs, what Scala EE Reflection's plug-in generated included, of both rows (Scala.js's JARs hold the class
  * files of their sources too), and fails where one could
  *
  *   - read a class's members, create an instance of it or call it through the JDK's reflection, a method handle, a
  *     dynamic proxy or a structural type,
  *   - load a class by its name, or find one on the class path,
  *   - reach the JDK's internals.
  *
  * What the compiler writes for lambdas, string concatenation and `lazy val`s is no reflection, and neither are a
  * class's name, a test whether a value is of a class, and a resource.
  *
  * This file, ClassFileScan.java and ReflectionScanFixture.java are the same in scala-ee-jax-rs, scala-ee-orm,
  * scala-ee-security and scala-ee-websocket; the build says what is scanned and what is allowed. The members with
  * stricter rules (no I/O, no threads, no locks in shared code) have scans of their own, ForbiddenApiScan.
  */
object ReflectionScan {

  /** A use that stands, in one class, and why. One that no class has any more fails the scan. */
  final case class Allowed(className: String, reference: String, reason: String)

  /** Classes, and packages where the name ends with `/`. */
  private val forbidden: Seq[(String, String)] = Seq(
    "java/lang/reflect/"            -> "java.lang.reflect",
    "java/beans/"                   -> "introspection",
    "java/util/ServiceLoader"       -> "a class found on the class path",
    "java/io/ObjectInputStream"     -> "Java's serialization, which creates and fills instances",
    "java/io/ObjectOutputStream"    -> "Java's serialization, which reads instances",
    "java/lang/invoke/MethodHandleProxies" -> "a dynamic proxy",
    "sun/misc/Unsafe"               -> "the JDK's internals",
    "sun/reflect/"                  -> "the JDK's internals",
    "jdk/internal/"                 -> "the JDK's internals",
    "scala/reflect/Selectable"      -> "a structural type, whose members are called through java.lang.reflect",
    "scala/Enumeration"             -> "scala.Enumeration, which reads its members' names through java.lang.reflect",
    "scala/scalajs/reflect/"        -> "Scala.js's registry of classes by name"
  )

  /** Classes of whose members only these are no reflection. */
  private val onlyMembers: Map[String, (Set[String], String)] = Map(
    "java/lang/Class" -> (
      Set("getName", "getSimpleName", "getTypeName", "isInstance", "isAssignableFrom", "cast", "isArray", "isPrimitive",
        "getComponentType", "desiredAssertionStatus", "getClassLoader", "getResource", "getResourceAsStream", "hashCode",
        "equals", "toString"),
      "a class read, created or loaded at run time"
    ),
    "java/lang/ClassLoader" -> (
      Set("getResource", "getResources", "getResourceAsStream", "getSystemResource", "getSystemResourceAsStream",
        "getSystemClassLoader", "getParent"),
      "a class loaded by its name"
    ),
    // `lookup` alone does nothing; what is done with it is a call of `Lookup`, which ClassFileScan reads.
    "java/lang/invoke/MethodHandles"        -> (Set("lookup"), "a method handle"),
    "java/lang/invoke/MethodHandles$Lookup" -> (Set.empty, "a member looked up by its name")
  )

  private def reasons(reference: String): Seq[String] = {
    val owner  = reference.takeWhile(_ != '.')
    val member = reference.drop(owner.length + 1)
    val byClass = forbidden.collect {
      case (name, why) if (name.endsWith("/") && owner.startsWith(name)) || owner == name || owner.startsWith(name + "$") => why
    }
    byClass ++ onlyMembers.get(owner).collect { case (fine, why) if member.nonEmpty && !fine(member) => why }
  }

  /** The class file's uses of reflection, with what each is. */
  private def findings(bytes: Array[Byte]): (String, Seq[(String, String)]) = {
    val read = ClassFileScan.read(bytes)
    read.className -> read.references.asScala.toSeq.flatMap(r => reasons(r).map(r -> _))
  }

  private def selfTest(): Unit = {
    val name     = "ReflectionScanFixture.class"
    val in       = getClass.getClassLoader.getResourceAsStream(name)
    if (in == null) sys.error(s"reflectionCheck: no $name beside the scan")
    val found    = try findings(in.readAllBytes())._2.map(_._1).toSet finally in.close()
    val expected = Set("java/lang/Class.forName", "java/lang/Class.getDeclaredConstructor", "java/lang/reflect/Constructor",
      "java/lang/reflect/Constructor.newInstance", "java/lang/reflect/Method", "java/lang/ClassLoader.loadClass",
      "java/util/ServiceLoader", "java/util/ServiceLoader.load", "java/lang/invoke/MethodHandles$Lookup.findVirtual",
      "java/lang/invoke/MethodHandles$Lookup.findVarHandle")
    if (found != expected)
      sys.error(s"reflectionCheck: the self-test missed ${(expected -- found).mkString(", ")} and found ${(found -- expected).mkString(", ")} besides")
  }

  /** Scans the published JARs, after a self-test, and writes the report. */
  def run(jars: Seq[File], allowed: Seq[Allowed], report: File, log: Logger): Unit = {
    selfTest()
    val text     = mutable.ArrayBuffer("Reflection at run time in the published JARs (project/ReflectionScan.scala); the self-test passed")
    val used     = mutable.Set.empty[Allowed]
    var problems = 0
    if (jars.isEmpty) sys.error("reflectionCheck: no JARs to scan")
    for (jar <- jars.sortBy(_.getName)) {
      val zip = new ZipFile(jar)
      try {
        val classes = zip.entries.asScala.filter(_.getName.endsWith(".class")).toSeq.sortBy(_.getName)
        if (classes.isEmpty) sys.error(s"reflectionCheck: no class files in $jar")
        text += s"${jar.getName}: ${classes.size} class files"
        for (entry <- classes; (name, uses) = findings(zip.getInputStream(entry).readAllBytes()); (reference, why) <- uses)
          allowed.find(a => a.className == name && (reference == a.reference || reference.startsWith(a.reference + "."))) match {
            case Some(a) => used += a; text += s"  allowed: $name -> $reference: ${a.reason}"
            case None    => problems += 1; text += s"  FOUND: $name -> $reference: $why"
          }
      } finally zip.close()
    }
    for (a <- allowed if !used(a)) { problems += 1; text += s"FOUND: nothing uses the exception ${a.className} -> ${a.reference} any more" }
    text += s"result: ${if (problems == 0) "PASS" else s"FAIL, $problems found"}"
    IO.writeLines(report, text.toSeq)
    text.foreach(l => if (l.contains("FOUND: ") || l.startsWith("result: FAIL")) log.error(s"[reflection] $l") else log.info(s"[reflection] $l"))
    if (problems > 0) sys.error(s"reflectionCheck: $problems uses of reflection, see $report")
  }
}
