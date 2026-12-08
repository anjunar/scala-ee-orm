package com.anjunar.scalaee.orm.core

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.spi.{Dialect, FailureKind, SqlFailure}

/** The statements of one root's aggregate in a dialect (5.1, 5.2, 5.4, 4.4; the dialect seam of 14.4). Every statement
  * answers one text column per row, a JSON row where it reads entities; the session binds the parameters the
  * statements of 5.2 name, as JSON text. The write statements answer one row, `[[id, version, generated…], …]`, or no
  * row when the guard found nothing (stale); a count that differs from the diff is the dialect's
  * [[FailureKind.AssertionFailed]].
  */
trait AggregateStatements:
  def root: EntityMapping
  /** Every owned collection of the aggregate, depth first: the order of the write statements' parameters. */
  def tree: Vector[CollectionMapping]
  /** The JSON row of a root at alias `r`, as `loadRoots` answers it (7.3). */
  def rootRow: String
  /** The JSON row of a root at another alias (a joined source, 7.1). */
  def rootRowAt(alias: String): String
  /** The roots with their columns and owned to-one entities, for an array of ids (4.2). */
  def loadRoots: String
  /** One load step of an owned collection for a chunk of owners (4.2). */
  def loadCollection(c: CollectionMapping): String
  /** A new aggregate (5.2). */
  def insert: String
  /** A save of aggregates that exist (5.2, 5.3, 5.4). */
  def update: String
  /** A delete with its version guard (4.4). */
  def delete: String
  /** The lock of a locking load (4.5). */
  def lock: String

/** Captured queries of one root type as statements of a dialect (7.1 to 7.3). */
trait QueryCompiler:
  def root: EntityMapping
  def roots(row: String, preds: Seq[Pred], sorts: Seq[Sort], limit: Option[Int], offset: Option[Int],
            extra: Vector[EntityMapping] = Vector.empty): Compiled
  def count(preds: Seq[Pred], extra: Vector[EntityMapping] = Vector.empty): Compiled
  def page(row: String, preds: Seq[Pred], sorts: Seq[Sort], size: Int, after: Option[Vector[Json]],
           extra: Vector[EntityMapping] = Vector.empty): Compiled
  def projection(select: Expr[?], preds: Seq[Pred], groups: Seq[Expr[?]], sorts: Seq[Sort], limit: Option[Int],
                 offset: Option[Int], extra: Vector[EntityMapping] = Vector.empty): (Compiled, Vector[Option[Codec]])
  def update(assigns: Seq[Assign], preds: Seq[Pred], extra: Vector[EntityMapping] = Vector.empty): Compiled
  def delete(preds: Seq[Pred], extra: Vector[EntityMapping] = Vector.empty): Compiled

/** PostgreSQL 19, the ORM's dialect since draft 0.2 (11): one statement per save with its assertion inside (5.4),
  * parameters as text cast in the statement (`$1::jsonb`), SQLSTATEs for failures.
  */
private[orm] object PostgresDialect extends Dialect:
  def name: String = "postgresql"

  def statements(root: EntityMapping, locales: Seq[String]): AggregateStatements = new PostgresStatements(root, locales)

  def compiler(root: EntityMapping, locales: Seq[String]): QueryCompiler = new PostgresQueryCompiler(root, locales)

  def bind(sql: String, params: Int): (String, Boolean, Boolean) = Statements.bind(sql, params)

  def placeholder(i: Int): String = "$" + i

  def rowsAsJson(select: String): String = s"select row_to_json(q)::text from ($select) q"

  /** A `uuid[]` literal, `{a,b}`, cast in the statement (`$1::uuid[]`). */
  def ids(ids: Iterable[java.util.UUID]): String =
    val b  = new java.lang.StringBuilder(2 + 37 * ids.size)
    val it = ids.iterator
    b.append('{')
    while it.hasNext do
      b.append(it.next().toString)
      if it.hasNext then b.append(',')
    b.append('}').toString

  def failure(f: SqlFailure): FailureKind = f.sqlState match
    case "22004" => FailureKind.AssertionFailed // error_on_null (5.4)
    case "23503" => FailureKind.ForeignKey
    case "23505" => FailureKind.Unique
    case _       => FailureKind.Other

  def create(schema: SchemaDef): Vector[String] = schema.create

  def dropTable(table: String): String = s"drop table if exists ${Mapping.quote(table)} cascade"
