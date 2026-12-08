package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.core.{Mapping, Schema}
import com.anjunar.scalaee.orm.spi.Dialect
import com.anjunar.scalaee.property.resolution.PropertyResolver
import com.anjunar.scalaee.reflection.Reflection

/** Prints the statement texts of the Order slice, for docs/phase1/evidence/statements.sql (AP0: docs/ap0/evidence). No database needed. */
@main def printStatements(): Unit =
  val mapping = new Mapping(new PropertyResolver)
  println("-- the schema (9), derived from the mapping")
  Schema.derive(mapping, Seq(Reflection.of[Manufacturer], Reflection.of[Product], Reflection.of[Customer], Reflection.of[Order]))
    .create.foreach(x => println(x + ";"))
  println()
  for d <- Seq(Reflection.of[Order], Reflection.of[Product], Reflection.of[Customer]) do
    val s = Dialect.postgresql.statements(mapping.of(d), Nil)
    println(s"-- ${d.name}: load the roots")
    println(s.loadRoots + ";")
    for c <- s.tree if !c.eager do
      println(s"\n-- ${d.name}: one load step of ${c.path}")
      println(s.loadCollection(c) + ";")
    println(s"\n-- ${d.name}: insert a new aggregate")
    println(s.insert + ";")
    println(s"\n-- ${d.name}: save (update)")
    println(s.update + ";")
    println(s"\n-- ${d.name}: delete")
    println(s.delete + ";")
    println()
