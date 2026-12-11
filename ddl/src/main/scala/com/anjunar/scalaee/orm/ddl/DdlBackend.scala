package com.anjunar.scalaee.orm.ddl

import com.anjunar.scalaee.orm.core.{ConstraintKind, Schema, SchemaDef}
import com.anjunar.scalaee.orm.core.Mapping.quote
import com.anjunar.scalaee.orm.schema.Catalog
import com.anjunar.scalaee.orm.spi.DbConnection

/** A database's part of the ORM DDL manager (14.6): the statements of a plan, the lock, the tables that exist and
  * what must happen around the migration's transaction. PostgreSQL's is [[PostgresDdl]]; SQLite's is in
  * `scala-ee-orm-sqlite` (`Sqlite.ddl`).
  */
trait DdlBackend:
  /** The dialect's name it belongs to (`Dialect.name`). */
  def name: String
  /** The tables of the database's schema, the history's included. */
  def tables(c: DbConnection): Set[String]
  /** A statement that takes the migration lock inside the transaction, if the transaction itself does not. */
  def lock: Option[String]
  /** The statements of `ops`, in order; `previous` and `target` are the whole models, for a database that rebuilds a
    * table to change it. `fills` are the backfills' values by (table, column) in the target's names: a required new
    * column gets its value in every row, a column set `not null` in the rows that hold null.
    */
  def render(ops: Vector[Op], previous: SchemaDef, target: SchemaDef, fills: Map[(String, String), Fill] = Map.empty): Vector[String]
  /** The database's tables as they are, read on the migration's connection, for the check of the live database
    * ([[Drift]]): types as `comparable` gives them.
    */
  def live(c: DbConnection): SchemaDef
  /** The model as this database can show it, to compare with `live`. */
  def comparable(model: SchemaDef): SchemaDef = model
  /** Statements before a revision's first ones (`early`, made before the hooks) for what its last ones (`late`, the
    * drops after the hooks) would leave standing in their way: none by default (F-W18-5).
    */
  def releases(early: Vector[Op], late: Vector[Op], previous: SchemaDef): Vector[String] = Vector.empty
  /** Before `BEGIN`, on the migration's connection. */
  def beforeTransaction(c: DbConnection): Unit = ()
  /** Before `COMMIT`: a check that throws to roll back. */
  def check(c: DbConnection): Unit = ()
  /** After the transaction, committed or not. */
  def afterTransaction(c: DbConnection): Unit = ()

object DdlBackend:
  /** The backend of a database's dialect: PostgreSQL's here; another dialect's module brings its own. */
  def postgresql: DdlBackend = PostgresDdl

/** PostgreSQL's statements (transactional DDL; `ALTER TABLE` does everything a plan asks). New tables get their
  * stable ids as comments, as the schema module of 9 writes them; their foreign keys come after all new tables.
  */
object PostgresDdl extends DdlBackend:
  def name: String = "postgresql"

  def tables(c: DbConnection): Set[String] =
    c.query("select table_name::text from information_schema.tables where table_schema = current_schema()", Nil).map(_.nn).toSet

  /** PostgreSQL's catalogue (`Catalog` of the schema module, 9), its types in the mapping's canonical names. */
  def live(c: DbConnection): SchemaDef =
    SchemaDef(Catalog.read(c).tables.map(t => t.copy(columns = t.columns.map(col => col.copy(sqlType = Schema.canonical(col.sqlType))))))

  override def comparable(model: SchemaDef): SchemaDef =
    SchemaDef(model.tables.map(t => t.copy(columns = t.columns.map(col => col.copy(sqlType = Schema.canonical(col.sqlType))))))

  /** A table dropped after the hooks keeps its foreign keys until then; PostgreSQL refuses to drop a key or an index one
    * of them stands on (2BP01), as Hibernate's translation tables stand on their entity's `(id, tenant)` key, and a
    * table another dropped table still references (F-W18-5). Such a foreign key goes first; the table itself stays for
    * the hooks to read.
    */
  override def releases(early: Vector[Op], late: Vector[Op], previous: SchemaDef): Vector[String] =
    def key(t: String, name: String) =
      previous.table(t).exists(_.constraints.exists(k => k.name == name && k.kind != ConstraintKind.ForeignKey))
    val dropped = late.collect { case Op.DropTable(t) => t }
    val keyed = early.collect {
      case Op.DropConstraint(t, k) if key(t, k) => t
      case Op.DropIndex(t, _)                   => t
    }.toSet ++ dropped
    for
      table <- dropped
      t     <- previous.table(table).toVector
      k     <- t.constraints if k.kind == ConstraintKind.ForeignKey && k.references.exists(keyed)
    yield s"alter table ${quote(table)} drop constraint ${quote(k.name)}"

  /** One lock per database for the ORM's migrations (the text `ORMDDL01` as a number). */
  val lock: Option[String] = Some("select pg_advisory_xact_lock(5786352661744717873)::text")

  def render(ops: Vector[Op], previous: SchemaDef, target: SchemaDef, fills: Map[(String, String), Fill]): Vector[String] =
    def t(n: String) = quote(n)
    def fill(n: String, c: String): Option[String] = fills.get((n, c)).map(_.sql(_.toString, identity))
    val laterFks = Vector.newBuilder[String]
    val out = ops.flatMap {
      case Op.CreateTable(td) =>
        val cols  = td.columns.map(Schema.columnClause)
        val inner = td.constraints.filterNot(_.kind == ConstraintKind.ForeignKey).map(_.clause)
        laterFks ++= td.constraints.filter(_.kind == ConstraintKind.ForeignKey).map(k => s"alter table ${t(td.name)} add ${k.clause}")
        Vector(s"create table ${t(td.name)} (${(cols ++ inner).mkString(", ")})") ++
          td.indexes.map(i => Schema.createIndex(td.name, i)) ++ Schema.comments(td)
      case Op.DropTable(n)                   => Vector(s"drop table ${t(n)}")
      case Op.RenameTable(from, to)          => Vector(s"alter table ${t(from)} rename to ${t(to)}")
      case Op.AddColumn(n, c)                =>
        val comment = c.id.map(id => s"comment on column ${t(n)}.${quote(c.name)} is '${Schema.IdPrefix}${id.replace("'", "''")}'")
        fill(n, c.name) match
          case Some(v) =>
            // added nullable, filled, then required
            Vector(s"alter table ${t(n)} add column ${Schema.columnClause(c.copy(nullable = true))}",
              s"update ${t(n)} set ${quote(c.name)} = $v",
              s"alter table ${t(n)} alter column ${quote(c.name)} set not null") ++ comment
          case None => Vector(s"alter table ${t(n)} add column ${Schema.columnClause(c)}") ++ comment
      case Op.DropColumn(n, c)               => Vector(s"alter table ${t(n)} drop column ${quote(c)}")
      case Op.RenameColumn(n, from, to)      => Vector(s"alter table ${t(n)} rename column ${quote(from)} to ${quote(to)}")
      case Op.ChangeType(n, c, _, to)        => Vector(s"alter table ${t(n)} alter column ${quote(c)} type $to")
      case Op.SetNotNull(n, c)               =>
        fill(n, c).map(v => s"update ${t(n)} set ${quote(c)} = $v where ${quote(c)} is null").toVector :+
          s"alter table ${t(n)} alter column ${quote(c)} set not null"
      case Op.DropNotNull(n, c)              => Vector(s"alter table ${t(n)} alter column ${quote(c)} drop not null")
      case Op.SetDefault(n, c, d)            =>
        Vector(s"alter table ${t(n)} alter column ${quote(c)} ${d.fold("drop default")(x => s"set default $x")}")
      case Op.AddConstraint(n, k)            => Vector(s"alter table ${t(n)} add ${k.clause}")
      case Op.DropConstraint(n, k)           => Vector(s"alter table ${t(n)} drop constraint ${quote(k)}")
      case Op.RenameConstraint(n, from, to)  => Vector(s"alter table ${t(n)} rename constraint ${quote(from)} to ${quote(to)}")
      case Op.CreateIndex(n, i)              => Vector(Schema.createIndex(n, i))
      case Op.DropIndex(_, i)                => Vector(s"drop index ${quote(i)}")
      case Op.RenameIndex(_, from, to)       => Vector(s"alter index ${quote(from)} rename to ${quote(to)}")
    }
    out ++ laterFks.result()
