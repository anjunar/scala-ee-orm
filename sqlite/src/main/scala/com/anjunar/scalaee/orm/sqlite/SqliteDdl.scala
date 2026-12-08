package com.anjunar.scalaee.orm.sqlite

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.core.{ColumnDef, ConstraintDef, ConstraintKind, IndexDef, Schema, SchemaDef, TableDef}
import com.anjunar.scalaee.orm.core.Mapping.quote
import com.anjunar.scalaee.orm.ddl.{DdlBackend, Fill, Op}
import com.anjunar.scalaee.orm.spi.DbConnection

/** SQLite's part of the ORM DDL manager (14.6). SQLite's `ALTER TABLE` renames tables and columns and adds and drops
  * columns; everything else (nullability, defaults, constraints, a required column without a default) rebuilds the
  * table, as SQLite's documentation prescribes: a new table of the target's definition, the rows copied over, the old
  * one dropped and the new one renamed, its indexes created again. The migration runs with foreign keys off (a pragma
  * that only works outside a transaction) and checks them (`foreign_key_check`) before it commits. The transaction
  * itself holds the write lock (`BEGIN IMMEDIATE`, the sources').
  */
private[orm] object SqliteDdl extends DdlBackend:
  /** A localized column in one locale in an index's SQL, `("title" ->> 'de')` (WP2). */
  private[sqlite] val LocaleKey = """\(\s*"((?:[^"]|"")+)"\s*->>\s*'((?:[^']|'')*)'\s*\)""".r

  def name: String = "sqlite"

  def tables(c: DbConnection): Set[String] =
    c.query("select name from sqlite_schema where type = 'table' and name not like 'sqlite_%'", Nil).map(_.nn).toSet

  val lock: Option[String] = None

  private def lit(s: String): String = "'" + s.replace("'", "''") + "'"
  private def rows(c: DbConnection, sql: String): Vector[Vector[Json]] =
    Json.parse(c.query(sql, Nil).head.nn) match
      case Json.Arr(xs) => xs.collect { case Json.Arr(r) => r }
      case _            => Vector.empty
  private def str(j: Json): String = j match
    case Json.Str(s) => s
    case other       => other.render
  private def int(j: Json): Int = str(j).toInt

  /** SQLite's tables from its pragmas: the columns (`table_info`), the primary key's columns, the foreign keys
    * (`foreign_key_list`), the unique keys and the indexes (`index_list`, `index_info`). SQLite has no names for keys.
    */
  def live(c: DbConnection): SchemaDef =
    SchemaDef(tables(c).toVector.sorted.map { t =>
      val cols = rows(c, "select json_group_array(json_array(name, lower(type), \"notnull\", pk)) from pragma_table_info(" + lit(t) + ")")
      val columns = cols.map(r => ColumnDef(str(r(0)), str(r(1)), int(r(2)) == 0, None, None, t))
      val pk = cols.filter(r => int(r(3)) > 0).sortBy(r => int(r(3))).map(r => str(r(0)))
      val fks = rows(c, "select json_group_array(json_array(id, seq, \"table\", \"from\")) from pragma_foreign_key_list(" + lit(t) + ")")
        .groupBy(r => int(r(0))).toVector.sortBy(_._1).map { (_, rs) =>
          val sorted = rs.sortBy(r => int(r(1)))
          ConstraintDef("", ConstraintKind.ForeignKey, sorted.map(r => str(r(3))), Some(str(sorted.head(2))), false, false, Vector.empty, "")
        }
      // an expression key (a localized column in one locale, WP2) has no name in index_info: read it from the index's SQL
      val idx = rows(c, s"select json_group_array(json_array(il.name, il.origin, (select json_group_array(ii.name) from " +
        s"pragma_index_info(il.name) ii), (select m.sql from sqlite_master m where m.type = 'index' and m.name = il.name))) " +
        s"from pragma_index_list(${lit(t)}) il")
      def idxCols(r: Vector[Json]) =
        val names = r(2) match
          case Json.Arr(xs) => xs
          case Json.Str(s)  => Json.parse(s) match
            case Json.Arr(xs) => xs
            case _            => Vector.empty
          case _ => Vector.empty
        val expressions = (if r.size > 3 then r(3) else Json.Null) match
          case Json.Str(sql) => SqliteDdl.LocaleKey.findAllMatchIn(sql)
              .map(m => Schema.localeKeyOf(m.group(1).replace("\"\"", "\""), m.group(2).replace("''", "'"))).toVector
          case _ => Vector.empty
        var e = 0
        names.map {
          case Json.Null => { val k = expressions.lift(e).getOrElse("?"); e += 1; k }
          case other     => str(other)
        }
      val uniques = idx.filter(r => str(r(1)) == "u")
        .map(r => ConstraintDef("", ConstraintKind.Unique, idxCols(r), None, false, false, Vector.empty, ""))
      val indexes = idx.filter(r => str(r(1)) == "c").map(r => IndexDef(str(r(0)), idxCols(r)))
      val keys = (if pk.isEmpty then Vector.empty else Vector(ConstraintDef("", ConstraintKind.PrimaryKey, pk, None, false, false, Vector.empty, ""))) ++
        uniques ++ fks
      TableDef(t, None, columns, keys, indexes, t)
    })

  /** The model as `create` makes it: SQLite's column types, no checks (SQLite does not report them), no unique key of
    * a list's positions.
    */
  override def comparable(model: SchemaDef): SchemaDef =
    SchemaDef(model.tables.map(t => t.copy(
      columns = t.columns.map(col => col.copy(sqlType = Sqlite.columnType(col.sqlType))),
      constraints = t.constraints.filterNot(k => k.kind == ConstraintKind.Check ||
        (k.kind == ConstraintKind.Unique && k.deferrable && k.columns.contains("position"))))))

  override def beforeTransaction(c: DbConnection): Unit = c.query("pragma foreign_keys = off", Nil)

  override def check(c: DbConnection): Unit =
    val broken = c.query("select \"table\" || ' -> ' || \"parent\" from pragma_foreign_key_check", Nil)
    if broken.nonEmpty then
      throw new IllegalStateException(s"the migration breaks foreign keys: ${broken.distinct.mkString(", ")}; nothing was changed")

  override def afterTransaction(c: DbConnection): Unit = c.query("pragma foreign_keys = on", Nil)

  /** The changes `ALTER TABLE` cannot make. */
  private def rebuilds(op: Op): Boolean = op match
    case _: Op.SetNotNull | _: Op.DropNotNull | _: Op.SetDefault | _: Op.AddConstraint | _: Op.DropConstraint => true
    case Op.AddColumn(_, c) => !c.nullable && c.default.isEmpty
    case _                  => false

  private val Scratch = "__orm_rebuild"

  def render(ops: Vector[Op], previous: SchemaDef, target: SchemaDef, fills: Map[(String, String), Fill]): Vector[String] =
    val rebuilt = ops.filter(rebuilds).map(_.table).toSet
    val native = ops.flatMap {
      case Op.RenameTable(from, to)           => Vector(s"alter table ${quote(from)} rename to ${quote(to)}")
      case op if rebuilt(op.table)            => Vector.empty // the rebuild below makes it
      case Op.CreateTable(t)                  => Sqlite.create(SchemaDef(Vector(t)))
      case Op.DropTable(t)                    => Vector(s"drop table ${quote(t)}")
      case Op.AddColumn(t, c)                 =>
        val default = c.default.map(d => if d == "now()" then Sqlite.nowFor(c.sqlType) else d)
        Vector(s"alter table ${quote(t)} add column ${quote(c.name)} ${Sqlite.columnType(c.sqlType)}" +
          s"${if c.nullable then "" else " not null"}${default.fold("")(d => s" default $d")}")
      case Op.DropColumn(t, c)                => Vector(s"alter table ${quote(t)} drop column ${quote(c)}")
      case Op.RenameColumn(t, from, to)       => Vector(s"alter table ${quote(t)} rename column ${quote(from)} to ${quote(to)}")
      case _: Op.ChangeType                   => Vector.empty // a widening: integer to bigint, a size of text or decimal: the same SQLite type
      case _: Op.RenameConstraint             => Vector.empty // a name inside the table's text; SQLite does not use it
      case Op.CreateIndex(t, i)               => Vector(Schema.createIndex(t, i))
      case Op.DropIndex(_, i)                 => Vector(s"drop index ${quote(i)}")
      case Op.RenameIndex(t, from, to)        =>
        val cols = target.table(t).flatMap(_.indexes.find(_.name == to)).map(_.columns).getOrElse(Vector.empty)
        Vector(s"drop index ${quote(from)}", s"create index ${quote(to)} on ${quote(t)} (${cols.map(Schema.indexKey).mkString(", ")})")
      case other                              => throw new IllegalStateException(s"no SQLite statement for $other")
    }
    native ++ rebuilt.toVector.sorted.flatMap(t => rebuild(target.table(t).get, ops, previous, fills))

  /** The table `t` of the target, rebuilt from its previous version (renamed already, under `t.name`). A backfill's
    * value is selected for a new column, and for a kept one where it is null; it reads the old table's columns.
    */
  private def rebuild(t: TableDef, ops: Vector[Op], previous: SchemaDef, fills: Map[(String, String), Fill]): Vector[String] =
    val from = ops.collectFirst { case Op.RenameTable(f, to) if to == t.name => f }.getOrElse(t.name)
    val old  = previous.table(from).get
    def key(id: Option[String], n: String) = id.fold("name:" + n)("id:" + _)
    val oldCols = old.columns.map(c => key(c.id, c.name) -> c.name).toMap
    val kept    = t.columns.flatMap(c => oldCols.get(key(c.id, c.name)).map(o => c.name -> o)).toMap
    def value(f: Fill) = f.sql(b => if b then "1" else "0", n => kept.getOrElse(n, n))
    val copied  = t.columns.flatMap { c =>
      (kept.get(c.name), fills.get((t.name, c.name))) match
        case (Some(o), Some(f)) => Some(c.name -> s"coalesce(${quote(o)}, ${value(f)})")
        case (Some(o), None)    => Some(c.name -> quote(o))
        case (None, Some(f))    => Some(c.name -> value(f))
        case (None, None)       => None
    }
    Vector(
      createTableAs(t),
      s"insert into ${quote(Scratch)} (${copied.map((n, _) => quote(n)).mkString(", ")}) " +
        s"select ${copied.map(_._2).mkString(", ")} from ${quote(t.name)}",
      s"drop table ${quote(t.name)}",
      s"alter table ${quote(Scratch)} rename to ${quote(t.name)}"
    ) ++ t.indexes.map(i => Schema.createIndex(t.name, i))

  private def createTableAs(t: TableDef): String = Sqlite.createTable(t, Scratch)
