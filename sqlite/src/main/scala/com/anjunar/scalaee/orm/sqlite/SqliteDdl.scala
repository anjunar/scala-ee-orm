package com.anjunar.scalaee.orm.sqlite

import com.anjunar.scalaee.orm.core.{Schema, SchemaDef, TableDef}
import com.anjunar.scalaee.orm.core.Mapping.quote
import com.anjunar.scalaee.orm.ddl.{DdlBackend, Op}
import com.anjunar.scalaee.orm.spi.DbConnection

/** SQLite's part of the ORM DDL manager (14.6). SQLite's `ALTER TABLE` renames tables and columns and adds and drops
  * columns; everything else (nullability, defaults, constraints, a required column without a default) rebuilds the
  * table, as SQLite's documentation prescribes: a new table of the target's definition, the rows copied over, the old
  * one dropped and the new one renamed, its indexes created again. The migration runs with foreign keys off (a pragma
  * that only works outside a transaction) and checks them (`foreign_key_check`) before it commits. The transaction
  * itself holds the write lock (`BEGIN IMMEDIATE`, the sources').
  */
private[orm] object SqliteDdl extends DdlBackend:
  def name: String = "sqlite"

  def tables(c: DbConnection): Set[String] =
    c.query("select name from sqlite_schema where type = 'table' and name not like 'sqlite_%'", Nil).map(_.nn).toSet

  val lock: Option[String] = None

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

  def render(ops: Vector[Op], previous: SchemaDef, target: SchemaDef): Vector[String] =
    val rebuilt = ops.filter(rebuilds).map(_.table).toSet
    val native = ops.flatMap {
      case Op.RenameTable(from, to)           => Vector(s"alter table ${quote(from)} rename to ${quote(to)}")
      case op if rebuilt(op.table)            => Vector.empty // the rebuild below makes it
      case Op.CreateTable(t)                  => Sqlite.create(SchemaDef(Vector(t)))
      case Op.DropTable(t)                    => Vector(s"drop table ${quote(t)}")
      case Op.AddColumn(t, c)                 =>
        val default = c.default.map(d => if d == "now()" then Sqlite.now else d)
        Vector(s"alter table ${quote(t)} add column ${quote(c.name)} ${Sqlite.columnType(c.sqlType)}" +
          s"${if c.nullable then "" else " not null"}${default.fold("")(d => s" default $d")}")
      case Op.DropColumn(t, c)                => Vector(s"alter table ${quote(t)} drop column ${quote(c)}")
      case Op.RenameColumn(t, from, to)       => Vector(s"alter table ${quote(t)} rename column ${quote(from)} to ${quote(to)}")
      case _: Op.ChangeType                   => Vector.empty // integer to bigint: both are SQLite's integer
      case _: Op.RenameConstraint             => Vector.empty // a name inside the table's text; SQLite does not use it
      case Op.CreateIndex(t, i)               => Vector(Schema.createIndex(t, i))
      case Op.DropIndex(_, i)                 => Vector(s"drop index ${quote(i)}")
      case Op.RenameIndex(t, from, to)        =>
        val cols = target.table(t).flatMap(_.indexes.find(_.name == to)).map(_.columns).getOrElse(Vector.empty)
        Vector(s"drop index ${quote(from)}", s"create index ${quote(to)} on ${quote(t)} (${cols.map(quote).mkString(", ")})")
      case other                              => throw new IllegalStateException(s"no SQLite statement for $other")
    }
    native ++ rebuilt.toVector.sorted.flatMap(t => rebuild(target.table(t).get, ops, previous))

  /** The table `t` of the target, rebuilt from its previous version (renamed already, under `t.name`). */
  private def rebuild(t: TableDef, ops: Vector[Op], previous: SchemaDef): Vector[String] =
    val from = ops.collectFirst { case Op.RenameTable(f, to) if to == t.name => f }.getOrElse(t.name)
    val old  = previous.table(from).get
    def key(id: Option[String], n: String) = id.fold("name:" + n)("id:" + _)
    val oldCols = old.columns.map(c => key(c.id, c.name) -> c.name).toMap
    val kept    = t.columns.flatMap(c => oldCols.get(key(c.id, c.name)).map(o => c.name -> o))
    Vector(
      createTableAs(t),
      s"insert into ${quote(Scratch)} (${kept.map((n, _) => quote(n)).mkString(", ")}) " +
        s"select ${kept.map((_, o) => quote(o)).mkString(", ")} from ${quote(t.name)}",
      s"drop table ${quote(t.name)}",
      s"alter table ${quote(Scratch)} rename to ${quote(t.name)}"
    ) ++ t.indexes.map(i => Schema.createIndex(t.name, i))

  private def createTableAs(t: TableDef): String = Sqlite.createTable(t, Scratch)
