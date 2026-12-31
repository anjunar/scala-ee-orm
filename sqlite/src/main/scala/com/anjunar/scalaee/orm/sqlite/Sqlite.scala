package com.anjunar.scalaee.orm.sqlite

import com.anjunar.scalaee.orm.core.{AggregateStatements, ConstraintKind, EntityMapping, QueryCompiler, Schema, SchemaDef, Statements, TableDef}
import com.anjunar.scalaee.orm.core.Mapping.quote
import com.anjunar.scalaee.orm.spi.{Dialect, FailureKind, SqlFailure}

/** SQLite (3.45 or later) as the ORM's database (Q-O16, 14.4), beside PostgreSQL:
  *
  * {{{
  * val db = new Database(SqliteJdbcSource.file(path), dialect = Sqlite.dialect)
  * }}}
  *
  * The aggregates, the session and the queries are the same; what differs is below the dialect seam: a save is one
  * transaction of several statements checked by the session (5.4 without an assertion in the database), a locking load
  * holds the database's write lock (SQLite has no row locks), and the column types are SQLite's (`columnType`).
  * A source must open every connection with `PRAGMA foreign_keys = on` and begin transactions `IMMEDIATE`.
  */
object Sqlite:
  val dialect: Dialect = SqliteDialect

  /** The SQL a source recognises at the start of `Session.rows`' text: answer each row as one JSON object of its
    * columns by name (SQLite has no `row_to_json`; the driver knows the names).
    */
  val RowsAsJson = "/* scala-ee-orm: rows as json */ "

  /** SQLite's column type for one of the mapping's canonical PostgreSQL types (`Schema.canonical`): `text` for UUIDs,
    * instants, dates, `numeric` and JSON (arrays, maps, localized text), `integer` for integers and booleans, `real`
    * for doubles. The tables are `STRICT`.
    */
  def columnType(canonical: String): String = canonical match
    case "integer" | "bigint" | "boolean" => "integer"
    case "double precision"               => "real"
    case _                                => "text"

  /** An instant's text as stored: `yyyy-MM-ddTHH:mm:ss.fffffffffZ`, nine digits of fraction, so that text order is
    * time order. `v` is an instant as Java writes it (`Instant.toString`, UTC, `Z`).
    */
  def instant(v: String): String =
    s"(substr($v, 1, 19) || '.' || substr((case when substr($v, 20, 1) = '.' then rtrim(substr($v, 21), 'Z') else '' end) || '000000000', 1, 9) || 'Z')"

  /** The instant now, as stored. */
  val now: String = "(strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000000Z')"

  /** The local date and time now, as a `timestamp` is stored (WP12): nine digits of fraction, no zone. */
  val localNow: String = "(strftime('%Y-%m-%dT%H:%M:%f', 'now', 'localtime') || '000000')"

  /** `now()` of a column of the canonical type `sqlType`. */
  def nowFor(sqlType: String): String = if sqlType == "timestamp without time zone" then localNow else now

  /** The default of the model for a column of the canonical type `sqlType`, as SQLite takes it: a UUID (8.1.1) is a text. */
  def defaultFor(sqlType: String, default: String): String =
    if default == "now()" then nowFor(sqlType) else default.stripSuffix("::uuid")

  /** A localized column read in the session's exact locale, then in `languages` in turn, then in the first language
    * the value has in key order (8.2, D-I3). */
  def localizedRead(column: String, languages: Seq[String], required: Boolean = false): String =
    ((s"($column ->> ('$$.\"' || ${Statements.Locale} || '\"'))" +:
      languages.map(l => s"($column ->> '$$.${SqliteStatements.label(l)}')")) :+
      s"(select j.value from json_each($column) j order by j.key limit 1)")
      .++(if required then Seq("''") else Nil)
      .mkString("coalesce(", ", ", ")")

  /** The statements that create `schema` in an empty database: each table with its keys, its foreign keys (SQLite adds
    * none later) and its checks, then the indexes. Left out, and so stated: the deferrable unique key of a list's
    * positions (SQLite checks a unique key row by row, which a reorder in one statement would trip; the session's
    * diff keeps positions distinct) and the comments of the stable ids (SQLite has none).
    */
  def create(schema: SchemaDef): Vector[String] =
    val tables = schema.tables.map(t => createTable(t, t.name))
    tables ++ (for t <- schema.tables; i <- t.indexes yield Schema.createIndex(t.name, i))

  /** The `create table` of `t` under the name `name` (a rebuild's new table, 14.6), without its indexes. */
  def createTable(t: TableDef, name: String): String =
    val cols = t.columns.map { c =>
      val default = c.default.map(defaultFor(c.sqlType, _))
      s"${quote(c.name)} ${columnType(c.sqlType)}${if c.nullable then "" else " not null"}${default.fold("")(d => s" default $d")}"
    }
    val cons = t.constraints.filterNot(c => c.kind == ConstraintKind.Unique && c.deferrable && c.columns.contains("position"))
      .map(c => if c.kind == ConstraintKind.Unique then c.copy(deferrable = false).clause else c.clause)
    s"create table ${quote(name)} (${(cols ++ cons).mkString(", ")}) strict"

  /** The ORM DDL manager's backend for SQLite (14.6). */
  val ddl: com.anjunar.scalaee.orm.ddl.DdlBackend = SqliteDdl

private[orm] object SqliteDialect extends Dialect:
  def name: String = "sqlite"

  def statements(root: EntityMapping, locales: Seq[String]): AggregateStatements = new SqliteStatements(root, locales)

  def compiler(root: EntityMapping, locales: Seq[String]): QueryCompiler = new SqliteQueryCompiler(root, locales)

  /** The tenant and locale tokens as the parameters after the `params` given ones (`?n`, as everywhere in SQLite's
    * texts).
    */
  def bind(sql: String, params: Int): (String, Boolean, Boolean) =
    val t = sql.contains(Statements.Tenant)
    val l = sql.contains(Statements.Locale)
    var n = params
    var s = sql
    if t then { n += 1; s = s.replace(Statements.Tenant, s"?$n") }
    if l then { n += 1; s = s.replace(Statements.Locale, s"?$n") }
    (s, t, l)

  def placeholder(i: Int): String = "?" + i

  def rowsAsJson(select: String): String = Sqlite.RowsAsJson + select

  override def countedDml(dml: String, params: Vector[String | Null]): com.anjunar.scalaee.orm.core.Compiled =
    com.anjunar.scalaee.orm.core.CountingCompiled(dml + " returning 1", params)

  override def tableBehindCte(table: String): String = "main." + com.anjunar.scalaee.orm.core.Mapping.quote(table)
  // SQLite 3.54 inlines a filter named twice by itself; the hint (3.35 and later, every SQLite the ORM runs on) keeps it so
  override def filterCte: String = "as not materialized"

  // 1.1, WP10 (docs/uow/design.md 2.3, 7): one writer, every transaction serialisable; read-only by `query_only`
  override def begin(options: com.anjunar.scalaee.orm.TransactionOptions): Vector[String] =
    if options.readOnly then Vector("pragma query_only = on") else Vector.empty
  override def end(options: com.anjunar.scalaee.orm.TransactionOptions): Vector[String] =
    if options.readOnly then Vector("pragma query_only = off") else Vector.empty
  override def requiresNewInside(outerReadOnly: Boolean): Boolean = outerReadOnly

  /** A JSON array of the ids' text, read with `json_each`. */
  def ids(ids: Iterable[java.util.UUID]): String =
    val b  = new java.lang.StringBuilder(2 + 39 * ids.size)
    val it = ids.iterator
    b.append('[')
    while it.hasNext do
      b.append('"').append(it.next().toString).append('"')
      if it.hasNext then b.append(',')
    b.append(']').toString

  /** By SQLite's extended result code, which the sources report as `sqlState` (`SQLITE_CONSTRAINT_FOREIGNKEY`). */
  def failure(f: SqlFailure): FailureKind = f.sqlState match
    case "SQLITE_CONSTRAINT_FOREIGNKEY"                                => FailureKind.ForeignKey
    case "SQLITE_CONSTRAINT_UNIQUE" | "SQLITE_CONSTRAINT_PRIMARYKEY" => FailureKind.Unique
    case _                                                             => FailureKind.Other

  def create(schema: SchemaDef): Vector[String] = Sqlite.create(schema)

  private val UniqueFailed = """UNIQUE constraint failed: ([^)\r\n]+)""".r.unanchored

  /** SQLite's message names the columns, `UNIQUE constraint failed: t.a, t.b`. */
  override def uniqueColumns(f: SqlFailure): Option[(String, Vector[String])] =
    String.valueOf(f.getMessage) match
      case UniqueFailed(list) =>
        val cols = list.trim.split(", ").toVector.map(s => s.splitAt(s.indexOf('.')))
        if cols.isEmpty || cols.exists(_._1.isEmpty) || cols.map(_._1).distinct.size != 1 then None
        else Some((cols.head._1, cols.map(_._2.drop(1))))
      case _ => None
  def dropTable(table: String): String = s"drop table if exists ${quote(table)}"
