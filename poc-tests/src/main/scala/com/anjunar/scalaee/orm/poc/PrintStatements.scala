package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.core.{Mapping, Statements}
import com.anjunar.scalaee.property.resolution.PropertyResolver
import com.anjunar.scalaee.reflection.Reflection

/** Prints the statement texts of the Order slice, for docs/ap0/evidence/statements.sql. No database needed. */
@main def printStatements(): Unit =
  val mapping = new Mapping(new PropertyResolver)
  for d <- Seq(Reflection.of[Order], Reflection.of[Product]) do
    val s = new Statements(mapping.of(d))
    println(s"-- ${d.name}: DDL (laboratory)")
    s.ddl.foreach(x => println(x + ";"))
    println(s"\n-- ${d.name}: load the roots")
    println(s.loadRoots + ";")
    for c <- s.root.collections do
      println(s"\n-- ${d.name}: one load step of ${c.name}")
      println(s.loadCollection(c) + ";")
    println(s"\n-- ${d.name}: insert a new aggregate")
    println(s.insert + ";")
    println(s"\n-- ${d.name}: save (update)")
    println(s.update + ";")
    println(s"\n-- ${d.name}: delete")
    println(s.delete + ";")
    println()
