package com.anjunar.scalaee.orm.ddl

import com.anjunar.scalaee.orm.core.{ConstraintKind, Schema, SchemaDef}
import com.anjunar.scalaee.orm.core.Mapping.quote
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
    * table to change it.
    */
  def render(ops: Vector[Op], previous: SchemaDef, target: SchemaDef): Vector[String]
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

  /** One lock per database for the ORM's migrations (the text `ORMDDL01` as a number). */
  val lock: Option[String] = Some("select pg_advisory_xact_lock(5786352661744717873)::text")

  def render(ops: Vector[Op], previous: SchemaDef, target: SchemaDef): Vector[String] =
    def t(n: String) = quote(n)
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
        Vector(s"alter table ${t(n)} add column ${Schema.columnClause(c)}") ++ comment
      case Op.DropColumn(n, c)               => Vector(s"alter table ${t(n)} drop column ${quote(c)}")
      case Op.RenameColumn(n, from, to)      => Vector(s"alter table ${t(n)} rename column ${quote(from)} to ${quote(to)}")
      case Op.ChangeType(n, c, _, to)        => Vector(s"alter table ${t(n)} alter column ${quote(c)} type $to")
      case Op.SetNotNull(n, c)               => Vector(s"alter table ${t(n)} alter column ${quote(c)} set not null")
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
