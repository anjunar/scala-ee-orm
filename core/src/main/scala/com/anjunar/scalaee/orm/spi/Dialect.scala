package com.anjunar.scalaee.orm.spi

import com.anjunar.scalaee.orm.core.{AggregateStatements, EntityMapping, PostgresDialect, QueryCompiler, SchemaDef}

/** The SQL a database speaks (Q-O16, 14.4): the statements of an aggregate, the rendering of queries, the binding of
  * parameters, the meaning of failures and the schema's DDL. `Database(source, dialect = …)` takes one; PostgreSQL is
  * the default and, in 1.0, the only one. The public API (entities, `Session`, the query DSL, the exceptions) names no
  * dialect; `sql"…"`, `Session.rows` and `DatabaseError.sqlState` are the database's own by nature.
  *
  * This interface is the seam SQLite's module of 1.1 implements, together with its own [[ConnectionSource]]. Its members
  * name the ORM's mapping model and are not frozen with 1.0's API: 1.1 may change them, which only the ORM's own
  * dialect modules implement.
  */
trait Dialect:
  /** `"postgresql"`, `"sqlite"`. */
  def name: String
  def statements(root: EntityMapping, locales: Seq[String]): AggregateStatements
  def compiler(root: EntityMapping, locales: Seq[String]): QueryCompiler
  /** The text a session sends for `sql` with `params` parameters before the tenant and the locale tokens (8.1, 8.2),
    * and whether the tenant and the locale are used.
    */
  def bind(sql: String, params: Int): (String, Boolean, Boolean)
  /** The placeholder of the `i`th parameter (from 1) in a `sql"…"` fragment's text. */
  def placeholder(i: Int): String
  /** The smallest statement the database answers, for `Database.ping` (1.1, WP22). */
  def ping: String = "select 1"
  /** A select that answers each row of `select` as one JSON object of text, keyed by column name (`Session.rows`). */
  def rowsAsJson(select: String): String
  /** Ids as the one parameter of `loadRoots` and of a load step (4.2). */
  def ids(ids: Iterable[java.util.UUID]): String
  def failure(f: SqlFailure): FailureKind
  /** A violated unique key's table and columns, where the database names its columns and not the key (SQLite): the
    * session finds the key's name in the mapping, for `UniqueViolation` (1.1, WP13). `None` where `f.constraint` names it.
    */
  def uniqueColumns(f: SqlFailure): Option[(String, Vector[String])] = None
  /** The statements that create `schema` in an empty database (9). */
  def create(schema: SchemaDef): Vector[String]
  /** Drops a table and what depends on it, if it exists. */
  def dropTable(table: String): String
  /** A table as the body of a common table expression of the same name reads it (D4, 1.1): PostgreSQL's `with` without
    * `recursive` already reads the table, SQLite needs the schema (`main."t"`), or it finds a circular reference.
    */
  def tableBehindCte(table: String): String = com.anjunar.scalaee.orm.core.Mapping.quote(table)
  /** What stands between the name and the body of a tenant's filtering common table expression (D4, 1.1): `as` where
    * the database inlines such a CTE anyway, `as not materialized` where it would otherwise materialize one the
    * fragment names twice and lose the table's indexes. Only these filters take it, never a writing CTE of a save.
    */
  def filterCte: String = "as"
  /** The statements after `BEGIN` that set a transaction's options (1.1, WP10; docs/uow/design.md 2.3); none by default. */
  def begin(options: com.anjunar.scalaee.orm.TransactionOptions): Vector[String] = Vector.empty
  /** As `begin(options)`, for a database whose statements depend on the major version of its server
    * (`DbConnection.serverVersion`), read only where they do (1.2).
    */
  def begin(options: com.anjunar.scalaee.orm.TransactionOptions, server: => Int): Vector[String] = begin(options)
  /** The statements after `COMMIT` or `ROLLBACK` that undo what `begin` set on the connection; none by default. */
  def end(options: com.anjunar.scalaee.orm.TransactionOptions): Vector[String] = Vector.empty
  /** Whether a `RequiresNew` transaction may begin while this session runs one (design 7): always on PostgreSQL; on a
    * database with one writer only inside a read-only one, or the inner one would wait for the outer one's lock.
    */
  def requiresNewInside(outerReadOnly: Boolean): Boolean = true

  /** What follows a locking select's lock clause for `wait` (1.1, WP15): PostgreSQL's `nowait`, `skip locked`; nothing
    * where the database has no row locks.
    */
  def lockWait(wait: com.anjunar.scalaee.orm.LockWait): String = ""
  /** A statement of the application's own that changes rows (1.1, WP15, D-S5: `Session.execute`), made to answer how
    * many: PostgreSQL wraps it, `with w as (<dml> returning 1) select count(*)`; a dialect whose DML cannot sit in a
    * common table expression answers a row per changed row instead.
    */
  def countedDml(dml: String, params: Vector[String | Null]): com.anjunar.scalaee.orm.core.Compiled =
    com.anjunar.scalaee.orm.core.Compiled("with w as (" + dml + " returning 1) select count(*)::text from w", params)
  /** Two statements for a lock time-out (1.1, WP15), where locks wait: the first answers the current time-out, the
    * second sets it for the transaction from its one parameter (milliseconds as `<n>ms`, or the value read). `None`
    * where locks never wait on a row.
    */
  def lockTimeout: Option[(String, String)] = None

object Dialect:
  /** PostgreSQL 15 and later (11), the default. */
  val postgresql: Dialect = PostgresDialect

/** What a database failure means to the ORM (4.6). */
enum FailureKind:
  /** The save's assertion (5.4): a count differed from the diff; `AggregateDamaged` or a stale root of `saveAll`. */
  case AssertionFailed
  /** A foreign key was violated: on delete, `StillReferenced`. */
  case ForeignKey
  /** A unique constraint was violated: `UniqueViolation`. */
  case Unique
  /** Anything else: `DatabaseError` with the database's code. */
  case Other
  /** A row lock was not available without waiting, or not within the lock time-out (1.1, WP15): `LockNotAvailable`. */
  case LockNotAvailable
