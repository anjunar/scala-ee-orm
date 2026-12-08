package com.anjunar.scalaee.orm.schema

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.core.{ColumnDef, ConstraintDef, ConstraintKind, IndexDef, Schema, SchemaDef, TableDef}
import com.anjunar.scalaee.orm.spi.{ConnectionSource, DbConnection}

/** The schema as the database has it (docs/ARCHITECTURE.md 9): the tables of the current schema with their columns,
  * constraints, plain indexes and the stable ids in their comments, read from PostgreSQL's catalogue in one statement.
  */
object Catalog:

  private val query: String =
    """select coalesce(json_agg(json_build_object(
      |  'name', c.relname,
      |  'comment', obj_description(c.oid, 'pg_class'),
      |  'columns', (select coalesce(json_agg(json_build_object(
      |      'name', a.attname, 'type', format_type(a.atttypid, a.atttypmod), 'nullable', not a.attnotnull,
      |      'default', pg_get_expr(d.adbin, d.adrelid), 'comment', col_description(c.oid, a.attnum)) order by a.attnum), '[]')
      |    from pg_attribute a left join pg_attrdef d on d.adrelid = a.attrelid and d.adnum = a.attnum
      |    where a.attrelid = c.oid and a.attnum > 0 and not a.attisdropped),
      |  'constraints', (select coalesce(json_agg(json_build_object(
      |      'name', k.conname, 'type', k.contype,
      |      'columns', (select json_agg(a.attname order by u.ord) from unnest(k.conkey) with ordinality u(n, ord)
      |                  join pg_attribute a on a.attrelid = c.oid and a.attnum = u.n),
      |      'references', (select r.relname from pg_class r where r.oid = k.confrelid),
      |      'cascade', k.confdeltype = 'c', 'deferrable', k.condeferrable,
      |      'definition', pg_get_constraintdef(k.oid)) order by k.conname), '[]')
      |    from pg_constraint k where k.conrelid = c.oid and k.contype in ('p', 'f', 'u', 'c')),
      |  'indexes', (select coalesce(json_agg(json_build_object(
      |      'name', i.relname,
      |      'columns', (select json_agg(coalesce(a.attname, pg_get_indexdef(x.indexrelid, u.ord::int, true)) order by u.ord)
      |                  from unnest(x.indkey::int2[]) with ordinality u(n, ord)
      |                  left join pg_attribute a on a.attrelid = c.oid and a.attnum = u.n and u.n <> 0)) order by i.relname), '[]')
      |    from pg_index x join pg_class i on i.oid = x.indexrelid
      |    where x.indrelid = c.oid and not exists (select 1 from pg_constraint k where k.conindid = x.indexrelid))
      |) order by c.relname), '[]')::text
      |from pg_class c where c.relnamespace = current_schema()::regnamespace and c.relkind in ('r', 'p')""".stripMargin

  /** The tables of the connection's current schema. */
  def read(source: ConnectionSource): SchemaDef =
    val c = source.lease()
    try read(c)
    finally c.release(false)

  /** The same on a connection already leased (the DDL manager's, inside its transaction, 14.6). */
  def read(c: DbConnection): SchemaDef =
    val text   = c.query(query, Nil).head
    val tables = Json.parse(text.nn).asInstanceOf[Json.Arr].elements.map(t => table(t.asInstanceOf[Json.Obj]))
    SchemaDef(tables)

  private def str(o: Json.Obj, k: String): Option[String] = o.get(k) match
    case Some(Json.Str(s)) => Some(s)
    case _                 => None
  private def bool(o: Json.Obj, k: String): Boolean = o.get(k).contains(Json.Bool(true))
  private def strs(o: Json.Obj, k: String): Vector[String] = o.get(k) match
    case Some(Json.Arr(xs)) => xs.collect { case Json.Str(s) => s }
    case _                  => Vector.empty
  private def objs(o: Json.Obj, k: String): Vector[Json.Obj] = o.get(k) match
    case Some(Json.Arr(xs)) => xs.collect { case x: Json.Obj => x }
    case _                  => Vector.empty

  /** The stable id in a comment, if it carries one. */
  private def id(comment: Option[String]): Option[String] =
    comment.filter(_.startsWith(Schema.IdPrefix)).map(_.drop(Schema.IdPrefix.length))

  private val literal = "'((?:[^']|'')*)'".r

  private def table(t: Json.Obj): TableDef =
    val name = str(t, "name").get
    val columns = objs(t, "columns").map { c =>
      ColumnDef(str(c, "name").get, str(c, "type").get, bool(c, "nullable"), str(c, "default"), id(str(c, "comment")), name)
    }
    val constraints = objs(t, "constraints").map { k =>
      val kind = str(k, "type").get match
        case "p" => ConstraintKind.PrimaryKey
        case "f" => ConstraintKind.ForeignKey
        case "u" => ConstraintKind.Unique
        case _   => ConstraintKind.Check
      val values =
        if kind == ConstraintKind.Check then literal.findAllMatchIn(str(k, "definition").getOrElse("")).map(_.group(1).replace("''", "'")).toVector
        else Vector.empty
      ConstraintDef(str(k, "name").get, kind, strs(k, "columns"), str(k, "references"), bool(k, "cascade"),
        bool(k, "deferrable"), values, str(k, "definition").getOrElse(""))
    }
    val indexes = objs(t, "indexes").map(i => IndexDef(str(i, "name").get, strs(i, "columns").map(Catalog.key)))
    TableDef(name, id(str(t, "comment")), columns, constraints, indexes, name)

  private val Expression = """^\(*"?((?:[^"]|"")+?)"? ->> '((?:[^']|'')*)'(?:::text)?\)*$""".r

  /** An index key as the catalogue answers it, in [[com.anjunar.scalaee.orm.core.IndexDef]]'s form: a column's name, or
    * PostgreSQL's text of a localized column in one locale, `("title" ->> 'de'::text)`, as `title ->> 'de'` (1.1, WP2).
    */
  def key(k: String): String = k match
    case Expression(col, l) => Schema.localeKeyOf(col.replace("\"\"", "\""), l.replace("''", "'"))
    case other              => other
