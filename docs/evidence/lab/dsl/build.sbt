// E-O7: scratch prototype of the alias-instance query DSL, compiled against a copy of the Scala EE Property core sources.
name := "orm-dsl-proto"
scalaVersion := "3.9.0"
libraryDependencies += "org.postgresql" % "postgresql" % "42.7.13"
Compile / run / fork := true
scalacOptions ++= Seq("-deprecation", "-feature")
