package com.anjunar.scalaee.orm.ddl

import com.anjunar.scalaee.orm.core.{ConstraintKind, SchemaDef, TableDef}

/** The check of the live database against a model (14.6): what differs in the model's tables, as the backend reads
  * them (`DdlBackend.live`) and as the database can show the model (`DdlBackend.comparable`). Compared: the tables, their
  * columns (type, nullability), primary, unique and foreign keys by their columns and target, and the indexes by their
  * columns. Not compared: names of keys and indexes, defaults, checks, stable ids, and tables outside the model.
  */
object Drift:
  def apply(expected: SchemaDef, live: SchemaDef): Vector[String] = apply(expected, live, extraIndexes = false)

  /** `extraIndexes`: indexes the database has beyond the model's are no drift (1.1, WP13): an operator's tuning. */
  def apply(expected: SchemaDef, live: SchemaDef, extraIndexes: Boolean): Vector[String] =
    expected.tables.flatMap(t => live.table(t.name).fold(Vector(s"${t.name}: the table is missing"))(table(t, _, extraIndexes)))

  private def keys(t: TableDef): Set[String] =
    t.constraints.filter(_.kind != ConstraintKind.Check)
      .map(k => s"${k.kind} (${k.columns.mkString(", ")})${k.references.fold("")(r => s" -> $r")}").toSet

  private def table(e: TableDef, a: TableDef, extraIndexes: Boolean): Vector[String] =
    val n       = e.name
    val actual  = a.columns.map(c => c.name -> c).toMap
    val columns = e.columns.flatMap { c =>
      actual.get(c.name) match
        case None => Vector(s"$n.${c.name}: the column is missing")
        case Some(x) =>
          (if x.sqlType != c.sqlType then Vector(s"$n.${c.name}: the type is ${x.sqlType}, the model's ${c.sqlType}") else Vector.empty) ++
            (if x.nullable != c.nullable then Vector(s"$n.${c.name}: ${if x.nullable then "nullable" else "not null"}, the model's ${if c.nullable then "nullable" else "not null"}") else Vector.empty)
    }
    val extra   = a.columns.filterNot(c => e.columns.exists(_.name == c.name)).map(c => s"$n.${c.name}: the column is not in the model")
    val (ek, ak) = (keys(e), keys(a))
    val (ei, ai) = (e.indexes.map(_.columns).toSet, a.indexes.map(_.columns).toSet)
    columns ++ extra ++
      (ek -- ak).toVector.sorted.map(k => s"$n: $k is missing") ++ (ak -- ek).toVector.sorted.map(k => s"$n: $k is not in the model") ++
      (ei -- ai).toVector.map(cs => s"$n: the index on (${cs.mkString(", ")}) is missing").sorted ++
      (if extraIndexes then Vector.empty else (ai -- ei).toVector.map(cs => s"$n: the index on (${cs.mkString(", ")}) is not in the model").sorted)
