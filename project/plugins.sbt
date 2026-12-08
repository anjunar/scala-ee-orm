// Scala EE ORM (docs/ARCHITECTURE.md 10.2): projectMatrix rows for the JVM and Scala.js, with the Scala.js version the
// siblings build with on sbt 2.1. Scala EE Reflection's plug-in, release 1.0.0 from the local Ivy repository until the
// family is on Maven Central, will describe the mapped classes.
addSbtPlugin("org.scala-js" % "sbt-scalajs" % "1.23.0")
addSbtPlugin("com.anjunar" % "sbt-scala-ee-reflection" % "1.0.0")
// Signing for Maven Central, as in the siblings. The keys stay with the owner; nothing in this build signs or publishes
// on its own.
addSbtPlugin("com.github.sbt" % "sbt-pgp" % "2.4.0")
