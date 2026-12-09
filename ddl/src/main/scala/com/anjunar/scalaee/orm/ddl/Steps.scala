package com.anjunar.scalaee.orm.ddl

import com.anjunar.scalaee.orm.core.SchemaDef
import com.anjunar.scalaee.orm.core.Mapping.quote

/** A value a backfill writes (14.6): declarative, so that it renders on every database and has a checksum. Columns are
  * named as in the target model.
  */
enum Fill:
  case Text(value: String)
  case Integer(value: Long)
  case Bool(value: Boolean)
  /** Another column of the same row. */
  case Column(name: String)
  /** The first value that is not null. */
  case Coalesce(fills: Vector[Fill])
  /** The values' text, joined; a null counts as empty. */
  case Concat(fills: Vector[Fill])

  /** A text that names the value exactly; its SHA-256 is part of the backfill's checksum. */
  def canonical: String = this match
    case Text(v)      => "'" + v.replace("'", "''") + "'"
    case Integer(v)   => v.toString
    case Bool(v)      => v.toString
    case Column(n)    => quote(n)
    case Coalesce(fs) => fs.map(_.canonical).mkString("coalesce(", ", ", ")")
    case Concat(fs)   => fs.map(_.canonical).mkString("concat(", ", ", ")")

  /** The SQL of the value. `bool` renders a boolean (SQLite has none), `column` a target column's name as the statement
    * reads it (SQLite's rebuild reads the old table).
    */
  def sql(bool: Boolean => String, column: String => String): String = this match
    case Text(v)                       => "'" + v.replace("'", "''") + "'"
    case Integer(v)                    => v.toString
    case Bool(v)                       => bool(v)
    case Column(n)                     => quote(column(n))
    case Coalesce(fs) if fs.size == 1  => fs.head.sql(bool, column)
    case Coalesce(fs)                  => fs.map(_.sql(bool, column)).mkString("coalesce(", ", ", ")")
    case Concat(fs)                    => fs.map(_.sql(bool, column)).mkString("concat(", ", ", ")")

object Fill:
  def text(v: String): Fill           = Text(v)
  def integer(v: Long): Fill          = Integer(v)
  def bool(v: Boolean): Fill          = Bool(v)
  def column(name: String): Fill      = Column(name)
  def coalesce(fills: Fill*): Fill    = Coalesce(fills.toVector)
  def concat(fills: Fill*): Fill      = Concat(fills.toVector)

/** The rows' value of a column that becomes required (14.6): a new required column of a table with rows, or a column
  * set `not null` that holds nulls (only those get the value). Used once: the history records its id and checksum, and
  * a recorded id with another checksum blocks the migration (a changed backfill needs a new id). A backfill the plan
  * does not need is ignored and not recorded.
  */
final case class Backfill(id: String, table: String, column: String, value: Fill):
  def checksum: String = Sha256.hex(s"backfill $table.$column = ${value.canonical}")

/** What a hook sees: the revision it runs in, the models before and after, and the migration's connection inside its
  * transaction, after the revision's DDL and before its check. SQL in the database's dialect (`placeholder(i)` for the
  * i-th parameter, from 1).
  */
trait HookContext:
  def revision: Int
  def dialect: String
  def previous: SchemaDef
  def target: SchemaDef
  def placeholder(i: Int): String
  /** Runs one statement and answers the first column of its rows. */
  def execute(sql: String, params: String*): Vector[String | Null]
  /** Where a hook that converts `table.column` ([[Hook.converts]]) reads the old values: the old column, renamed, until
    * it is dropped after the hooks.
    */
  def convertedFrom(table: String, column: String): String = DdlManager.oldColumn(column)

/** Data changes a backfill cannot express (14.6; the owner, 2026-12-08: "oh ja"): code run inside a migration's
  * transaction, once per database, in the first migration that finds its id unrecorded; a hook alone makes a revision
  * (the model unchanged). In a migration that creates the schema, adopts it or discards it, a hook is recorded as
  * skipped and not run (there are no rows of an earlier revision). `checksum` is the application's version of the code:
  * a recorded id with another checksum blocks the migration, so a changed hook needs a new id. A failure rolls the
  * whole migration back.
  *
  * A hook that moves data between columns says so (1.1, WP18; PostgreSQL only), and the revision's DDL is split
  * around the hooks: the additions run before them, the drops (`drop table`, `drop column`) and the `not null` of what
  * a hook fills after them, so a hook reads the columns the revision drops and writes the ones it adds.
  *
  * @param fills     columns (table, column, in the target's names) the hook gives their values: a new required one needs
  *                  no backfill; it is added nullable and made required after the hooks
  * @param converts  columns whose type changes in a way the planner refuses (`oid` to `bytea`): the old column is
  *                  renamed ([[HookContext.convertedFrom]]), the new one added nullable, the hook fills it, then the
  *                  old one is dropped and the new one made required where the model says so
  * @param approvals what the hook needs approved, as a destructive change does (`unlink:Core#Media.data`)
  */
final case class Hook(id: String, checksum: String, run: HookContext => Unit, fills: Seq[(String, String)] = Nil,
    converts: Seq[(String, String)] = Nil, approvals: Seq[String] = Nil)
