package com.anjunar.scalaee.orm.schema

import com.anjunar.scalaee.orm.core.{ColumnDef, ConstraintDef, ConstraintKind, IndexDef, Schema, SchemaDef, TableDef}
import com.anjunar.scalaee.orm.core.Mapping.quote

/** One difference between the mapping's schema and the database's (docs/ARCHITECTURE.md 9), with the statements that
  * remove it. `safe`: additive or a rename, no data is lost and nothing the application still needs goes away;
  * `apply-safe` runs these. `phase` orders the statements of several changes (renames, tables, columns, constraints,
  * foreign keys, indexes, comments).
  */
final case class Change(kind: String, subject: String, sql: Vector[String], safe: Boolean, phase: Int):
  override def toString: String = s"${if safe then "safe  " else "UNSAFE"} $kind $subject"

/** The comparison of two schemas: what the database lacks, has differently or has in excess, for the tables of the
  * mapping. Tables of the database the mapping does not know are left alone. A table or column whose `@SchemaId` the
  * database has under another name is renamed; constraints and indexes the database has under another name, with the
  * same definition, are renamed too.
  */
object SchemaDiff:

  def apply(expected: SchemaDef, actual: SchemaDef): Vector[Change] = apply(expected, actual, keepExtraIndexes = false)

  /** `keepExtraIndexes`: an index the database has beyond the mapping's is kept, not dropped (1.1, WP13). */
  def apply(expected: SchemaDef, actual: SchemaDef, keepExtraIndexes: Boolean): Vector[Change] =
    val out = Vector.newBuilder[Change]
    for t <- expected.tables do
      val byId   = t.id.flatMap(id => actual.tables.find(_.id.contains(id)))
      val byName = actual.table(t.name)
      byId.orElse(byName) match
        case None => out ++= create(t)
        case Some(a) =>
          if a.name != t.name then
            out += Change("rename table", s"${a.name} to ${t.name}",
              Vector(s"alter table ${quote(a.name)} rename to ${quote(t.name)}"), safe = true, 0)
          out ++= table(t, a, keepExtraIndexes)
    out.result().sortBy(_.phase)

  private def create(t: TableDef): Vector[Change] =
    val cols  = t.columns.map(Schema.columnClause)
    val inner = t.constraints.filterNot(_.kind == ConstraintKind.ForeignKey).map(_.clause)
    Vector(Change("create table", t.name, Vector(s"create table ${quote(t.name)} (${(cols ++ inner).mkString(", ")})"), safe = true, 1)) ++
      t.constraints.filter(_.kind == ConstraintKind.ForeignKey).map(c =>
        Change("add foreign key", s"${t.name}.${c.name}", Vector(s"alter table ${quote(t.name)} add ${c.clause}"), safe = true, 4)) ++
      t.indexes.map(i => Change("create index", s"${t.name}.${i.name}", Vector(Schema.createIndex(t.name, i)), safe = true, 5)) ++
      Schema.comments(t).map(sql => Change("set id", t.name, Vector(sql), safe = true, 6))

  private def table(t: TableDef, a: TableDef, keepExtraIndexes: Boolean): Vector[Change] =
    val out   = Vector.newBuilder[Change]
    val tq    = quote(t.name)
    // columns: by id, then by name
    val renamed = scala.collection.mutable.Map.empty[String, String] // the database's name -> the mapping's
    val matched = t.columns.map { c =>
      val hit = c.id.flatMap(id => a.columns.find(_.id.contains(id))).orElse(a.column(c.name))
      hit.foreach(h => if h.name != c.name then renamed(h.name) = c.name)
      c -> hit
    }
    for (c, hit) <- matched do
      hit match
        case None =>
          val safe = c.nullable || c.default.isDefined
          out += Change("add column", s"${t.name}.${c.name}", Vector(s"alter table $tq add column ${Schema.columnClause(c)}"),
            safe, 2)
        case Some(h) =>
          if h.name != c.name then
            out += Change("rename column", s"${t.name}.${h.name} to ${c.name}",
              Vector(s"alter table $tq rename column ${quote(h.name)} to ${quote(c.name)}"), safe = true, 0)
          val cq = quote(c.name)
          if h.sqlType != c.sqlType then
            out += Change("change type", s"${t.name}.${c.name} from ${h.sqlType} to ${c.sqlType}",
              Vector(s"alter table $tq alter column $cq type ${c.sqlType} using $cq::${c.sqlType}"), safe = false, 2)
          if h.nullable && !c.nullable then
            out += Change("set not null", s"${t.name}.${c.name}", Vector(s"alter table $tq alter column $cq set not null"), safe = false, 2)
          if !h.nullable && c.nullable then
            out += Change("drop not null", s"${t.name}.${c.name}", Vector(s"alter table $tq alter column $cq drop not null"), safe = true, 2)
          if h.default != c.default then
            out += Change("set default", s"${t.name}.${c.name}",
              Vector(c.default.fold(s"alter table $tq alter column $cq drop default")(d => s"alter table $tq alter column $cq set default $d")),
              safe = true, 2)
          if h.id != c.id && c.id.isDefined then
            out += Change("set id", s"${t.name}.${c.name}",
              Vector(s"comment on column $tq.$cq is '${Schema.IdPrefix}${c.id.get.replace("'", "''")}'"), safe = true, 6)
    val used = matched.flatMap(_._2).map(_.name).toSet
    for x <- a.columns if !used(x.name) do
      out += Change("drop column", s"${t.name}.${x.name}", Vector(s"alter table $tq drop column ${quote(x.name)}"), safe = false, 7)
    if t.id.isDefined && a.id != t.id then
      out += Change("set id", t.name, Vector(s"comment on table $tq is '${Schema.IdPrefix}${t.id.get.replace("'", "''")}'"), safe = true, 6)

    // constraints: by name; else one of the same definition under another name (after a rename) is renamed
    def cols(c: ConstraintDef) = c.columns.map(n => renamed.getOrElse(n, n))
    def sameCheck(e: ConstraintDef, x: ConstraintDef): Boolean = e.expression match
      case Some(_) => e.columns.toSet == cols(x).toSet && e.values == x.values && (x.expression.isEmpty || x.expression == e.expression)
      case None => e.columns == cols(x) && e.values == x.values && x.expression.isEmpty
    def same(e: ConstraintDef, x: ConstraintDef) =
      e.kind == x.kind && e.references == x.references && e.cascade == x.cascade && e.deferrable == x.deferrable &&
        (if e.kind == ConstraintKind.Check then sameCheck(e, x) else e.columns == cols(x))
    val takenC = scala.collection.mutable.Set.empty[String]
    for e <- t.constraints do
      val phase = if e.kind == ConstraintKind.ForeignKey then 4 else 3
      a.constraints.find(_.name == e.name) match
        case Some(x) =>
          takenC += x.name
          if !same(e, x) then
            out += Change("replace constraint", s"${t.name}.${e.name}",
              Vector(s"alter table $tq drop constraint ${quote(e.name)}", s"alter table $tq add ${e.clause}"), safe = false, phase)
        case None =>
          a.constraints.find(x => !takenC(x.name) && !t.constraints.exists(_.name == x.name) && same(e, x)) match
            case Some(x) =>
              takenC += x.name
              out += Change("rename constraint", s"${t.name}.${x.name} to ${e.name}",
                Vector(s"alter table $tq rename constraint ${quote(x.name)} to ${quote(e.name)}"), safe = true, 3)
            case None =>
              out += Change("add constraint", s"${t.name}.${e.name}", Vector(s"alter table $tq add ${e.clause}"), safe = true, phase)
    for x <- a.constraints if !takenC(x.name) do
      out += Change("drop constraint", s"${t.name}.${x.name}", Vector(s"alter table $tq drop constraint ${quote(x.name)}"), safe = false, 7)

    // indexes: by name; else one on the same columns under another name is renamed
    val takenI = scala.collection.mutable.Set.empty[String]
    for i <- t.indexes do
      a.indexes.find(_.name == i.name) match
        case Some(x) =>
          takenI += x.name
          if x.columns.map(n => renamed.getOrElse(n, n)) != i.columns then
            out += Change("replace index", s"${t.name}.${i.name}",
              Vector(s"drop index ${quote(i.name)}", Schema.createIndex(t.name, i)), safe = true, 5)
        case None =>
          a.indexes.find(x => !takenI(x.name) && !t.indexes.exists(_.name == x.name) && x.columns.map(n => renamed.getOrElse(n, n)) == i.columns) match
            case Some(x) =>
              takenI += x.name
              out += Change("rename index", s"${t.name}.${x.name} to ${i.name}",
                Vector(s"alter index ${quote(x.name)} rename to ${quote(i.name)}"), safe = true, 5)
            case None =>
              out += Change("create index", s"${t.name}.${i.name}", Vector(Schema.createIndex(t.name, i)), safe = true, 5)
    // an index another key or index of the table leads with in the same order is redundant (F-C4-10, a foreign key's
    // index an earlier version derived): dropping it loses nothing a query could use, so it is safe
    val leads = t.constraints.filter(k => k.kind == ConstraintKind.Unique || k.kind == ConstraintKind.PrimaryKey).map(_.columns) ++
      t.indexes.map(_.columns)
    for x <- a.indexes if !takenI(x.name) && !keepExtraIndexes do
      val redundant = leads.exists(_.startsWith(x.columns.map(n => renamed.getOrElse(n, n))))
      out += Change("drop index", s"${t.name}.${x.name}", Vector(s"drop index ${quote(x.name)}"), safe = redundant, 7)
    out.result()
