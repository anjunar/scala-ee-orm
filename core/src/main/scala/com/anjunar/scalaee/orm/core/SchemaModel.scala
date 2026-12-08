package com.anjunar.scalaee.orm.core

import com.anjunar.scalaee.orm.{Index, MappingException, SchemaId}
import com.anjunar.scalaee.orm.core.Mapping.quote
import com.anjunar.scalaee.property.resolution.LogicalProperty
import com.anjunar.scalaee.reflection.ClassDescriptor

// The schema as the mapping implies it (docs/ARCHITECTURE.md 9): tables, columns, constraints and indexes, each with
// a deterministic name, and the stable ids of `@SchemaId`. The schema module compares it with a database; the
// laboratory and the tests create it. Types are PostgreSQL's canonical names (`format_type`), so that a comparison
// with the catalogue is a comparison of strings.

/** A column. `id` is its `@SchemaId`; `source` the member it comes from (`Order.status`). */
final case class ColumnDef(name: String, sqlType: String, nullable: Boolean, default: Option[String], id: Option[String],
                           source: String)

enum ConstraintKind:
  case PrimaryKey, ForeignKey, Unique, Check

/** A constraint. `values` are a check's admitted values (an enum's cases); `source` the member the mapper maps a
  * violation back to (4.6).
  */
final case class ConstraintDef(
    name: String,
    kind: ConstraintKind,
    columns: Vector[String],
    references: Option[String] = None,
    cascade: Boolean = false,
    deferrable: Boolean = false,
    values: Vector[String] = Vector.empty,
    source: String = ""
):
  /** The clause of `create table` or `alter table … add`. */
  def clause: String =
    val cols = columns.map(quote).mkString(", ")
    val body = kind match
      case ConstraintKind.PrimaryKey => s"primary key ($cols)"
      case ConstraintKind.ForeignKey =>
        s"foreign key ($cols) references ${quote(references.get)} (\"id\")${if cascade then " on delete cascade" else ""}"
      case ConstraintKind.Unique =>
        s"unique ($cols)${if deferrable then " deferrable initially immediate" else ""}"
      case ConstraintKind.Check =>
        s"check (${quote(columns.head)} in (${values.map(v => "'" + v.replace("'", "''") + "'").mkString(", ")}))"
    s"constraint ${quote(name)} $body"

/** A plain index (not one that backs a constraint). */
final case class IndexDef(name: String, columns: Vector[String])

/** A table. `id` is the class's `@SchemaId`; `source` the class it comes from. */
final case class TableDef(name: String, id: Option[String], columns: Vector[ColumnDef], constraints: Vector[ConstraintDef],
                          indexes: Vector[IndexDef], source: String):
  def column(name: String): Option[ColumnDef] = columns.find(_.name == name)

final case class SchemaDef(tables: Vector[TableDef]):
  def table(name: String): Option[TableDef] = tables.find(_.name == name)

  /** The statements that create it in an empty database: the tables with their keys, unique and check constraints,
    * then the foreign keys (a reference may point at a table created later, or round), the indexes and the comments
    * that carry the stable ids.
    */
  def create: Vector[String] =
    val tablesDdl = tables.map { t =>
      val cols  = t.columns.map(Schema.columnClause)
      val inner = t.constraints.filterNot(_.kind == ConstraintKind.ForeignKey).map(_.clause)
      s"create table ${quote(t.name)} (${(cols ++ inner).mkString(", ")})"
    }
    val fks = for t <- tables; c <- t.constraints if c.kind == ConstraintKind.ForeignKey yield
      s"alter table ${quote(t.name)} add ${c.clause}"
    val idx = for t <- tables; i <- t.indexes yield Schema.createIndex(t.name, i)
    val comments = tables.flatMap(Schema.comments)
    tablesDdl ++ fks ++ idx ++ comments

object Schema:
  /** The prefix of a comment that carries a stable id. */
  val IdPrefix = "scala-ee-orm id="

  def columnClause(c: ColumnDef): String =
    s"${quote(c.name)} ${c.sqlType}${if c.nullable then "" else " not null"}${c.default.fold("")(d => s" default $d")}"

  def createIndex(table: String, i: IndexDef): String =
    s"create index ${quote(i.name)} on ${quote(table)} (${i.columns.map(quote).mkString(", ")})"

  def comments(t: TableDef): Vector[String] =
    t.id.map(id => s"comment on table ${quote(t.name)} is '${IdPrefix}${id.replace("'", "''")}'").toVector ++
      t.columns.flatMap(c => c.id.map(id => s"comment on column ${quote(t.name)}.${quote(c.name)} is '${IdPrefix}${id.replace("'", "''")}'"))

  /** PostgreSQL's canonical name of a type the mapping writes in its short form. */
  def canonical(sqlType: String): String = sqlType match
    case t if t.endsWith("[]") => canonical(t.dropRight(2)) + "[]"
    case "int4"                => "integer"
    case "int8"                => "bigint"
    case "float8"              => "double precision"
    case "bool"                => "boolean"
    case "timestamptz"         => "timestamp with time zone"
    case other                 => other

  /** A name of at most 63 bytes, PostgreSQL's limit: a longer one is cut and given a hash, so that it stays unique. */
  def name(parts: String*): String =
    val n = parts.mkString("_")
    if n.length <= 63 then n
    else
      val h = Integer.toHexString(n.hashCode)
      n.take(62 - h.length) + "_" + h

  /** The schema of the aggregates of `roots` and of their owned entities. */
  def derive(mapping: Mapping, roots: Seq[ClassDescriptor[?]]): SchemaDef =
    val ms = roots.map(mapping.of).toVector
    for m <- ms if !m.isRoot do throw new MappingException(s"${m.descriptor.name} is not a Root; the schema is derived from roots")
    val tables = ms.flatMap(m => m +: m.tree.map(_.element)).distinctBy(_.descriptor.id.value)
    val dup    = tables.groupBy(_.table).collect { case (t, xs) if xs.size > 1 => t }
    if dup.nonEmpty then throw new MappingException(s"two classes map to the table ${dup.head}")
    val schema = SchemaDef(tables.map(table(mapping, _)))
    val ids    = schema.tables.flatMap(_.id)
    for (id, n) <- ids.groupBy(identity).view.mapValues(_.size) if n > 1 do
      throw new MappingException(s"@SchemaId(\"$id\") is on two classes (9)")
    for t <- schema.tables; c <- t.constraints if c.kind == ConstraintKind.ForeignKey && schema.table(c.references.get).isEmpty do
      throw new MappingException(s"${c.source}: references ${c.references.get}, which is not among the roots of the schema")
    schema

  private def annotation[A](p: LogicalProperty[Any])(using ct: scala.reflect.ClassTag[A]): Option[A] =
    p.annotations.iterator.flatMap(_.instance).collectFirst { case a: A => a }

  private def table(mapping: Mapping, e: EntityMapping): TableDef =
    val t        = e.table
    val cls      = e.descriptor.name
    val parent   = e.parent
    val idCol    = ColumnDef(e.id.column, "uuid", nullable = false, None, None, s"$cls.id")
    val version  = e.version.map(v => ColumnDef(v.column, "bigint", nullable = false, None, None, s"$cls.version")).toVector
    val owner    = parent.toVector.map(p => ColumnDef(p.ownerColumn, "uuid", nullable = false, None, None, p.path))
    val position = parent.filter(_.ordered).toVector.map(p => ColumnDef("position", "integer", nullable = false, None, None, p.path))
    val data = e.data.map { c =>
      val default = if c.generated && c.codec.sqlType == "timestamptz" then Some("now()") else None
      ColumnDef(c.column, canonical(c.codec.sqlType), c.codec.nullable, default, annotation[SchemaId](c.property).map(_.id),
        s"$cls.${c.name}")
    }
    val columns = (idCol +: version) ++ owner ++ position ++ data
    for (n, k) <- columns.groupBy(_.name).view.mapValues(_.size) if k > 1 do
      throw new MappingException(s"$cls: two members map to the column $n of $t")
    for (id, k) <- columns.flatMap(_.id).groupBy(identity).view.mapValues(_.size) if k > 1 do
      throw new MappingException(s"$cls: @SchemaId(\"$id\") is on two members (9)")

    val pk = ConstraintDef(name(t, "pkey"), ConstraintKind.PrimaryKey, Vector("id"), source = s"$cls.id")
    val ownership = parent.toVector.flatMap { p =>
      val fk  = ConstraintDef(name(t, p.ownerColumn, "fkey"), ConstraintKind.ForeignKey, Vector(p.ownerColumn),
        Some(p.owner.table), cascade = true, source = p.path)
      val key = p.holding match
        case Holding.List => Vector(ConstraintDef(name(t, p.ownerColumn, "position", "key"), ConstraintKind.Unique,
            Vector(p.ownerColumn, "position"), deferrable = true, source = p.path))
        case Holding.One => Vector(ConstraintDef(name(t, p.ownerColumn, "key"), ConstraintKind.Unique,
            Vector(p.ownerColumn), deferrable = true, source = p.path))
        case Holding.Set => Vector.empty
      fk +: key
    }
    def base(c: Codec): Codec = c match
      case o: Codec.Optional => base(o.inner)
      case other             => other
    val references = e.data.flatMap { c =>
      base(c.codec) match
        case r: Codec.Reference =>
          Some(ConstraintDef(name(t, c.column, "fkey"), ConstraintKind.ForeignKey, Vector(c.column),
            Some(mapping.of(r.target).table), source = s"$cls.${c.name}"))
        case _ => None
    }
    val checks = e.data.flatMap { c =>
      base(c.codec) match
        case en: Codec.EnumText =>
          Some(ConstraintDef(name(t, c.column, "check"), ConstraintKind.Check, Vector(c.column), values = en.caseNames,
            source = s"$cls.${c.name}"))
        case _ => None
    }
    // indexes: every foreign key column a unique key does not already lead with, and every @Index member
    val leading = ownership.filter(_.kind == ConstraintKind.Unique).map(_.columns.head).toSet
    val fkIdx = (ownership ++ references).filter(_.kind == ConstraintKind.ForeignKey).map(_.columns.head)
      .filterNot(leading).map(col => IndexDef(name(t, col, "idx"), Vector(col)))
    val asked = e.data.filter(c => annotation[Index](c.property).isDefined).map(_.column)
      .filterNot(col => fkIdx.exists(_.columns.head == col))
      .map(col => IndexDef(name(t, col, "idx"), Vector(col)))
    TableDef(t, e.descriptor.annotation[SchemaId].map(_.id), columns, (pk +: ownership) ++ references ++ checks,
      fkIdx ++ asked, cls)
