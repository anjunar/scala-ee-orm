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
  /** Every many-to-many member of the aggregate (1.1, WP11), `root.linkTree`: after the tree's, the write statements
    * take two parameters per member in an update (the removed and the added links), one in an insert.
    */
  def links: Vector[LinkMapping] = Vector.empty
  /** One load step of a many-to-many member for a chunk of owners (WP11): `[owner id, root version, target id or null]`
    * per row, grouped by owner.
    */
  def loadLinks(l: LinkMapping): String = throw new UnsupportedOperationException(s"${l.path}: no link statements in this dialect")
  /** A new aggregate (5.2). */
  def insert: String
  /** A save of aggregates that exist (5.2, 5.3, 5.4). */
  def update: String
  /** A new aggregate as several statements in one transaction, for a dialect without data-modifying CTEs (SQLite,
    * 14.4); empty where `insert` is the one statement. Each step gets every parameter of `insert`.
    */
  def insertSteps: Vector[WriteStep] = Vector.empty
  /** A save of aggregates that exist as several statements, as `insertSteps`; empty where `update` is the one. */
  def updateSteps: Vector[WriteStep] = Vector.empty
  /** A delete with its version guard (4.4). */
  def delete: String
  /** The lock of a locking load (4.5). */
  def lock: String
  /** The root's version raised by one without a change (1.1, WP15, D-S5): `(id, version)` guarded, the new version
    * answered, no row where it is stale or gone.
    */
  def forceIncrement: String = throw new UnsupportedOperationException(s"${getClass.getName}: no forceIncrement (1.1)")


/** One statement of a save that is several (14.4): its text, and what its rows must be. The session runs the steps in
  * order in one transaction and checks each, so that a save keeps the guarantees of 5.4 without an assertion inside
  * the database: a count that differs from the diff is `AggregateDamaged`, a root not written is `StaleAggregate`, and
  * nothing of the save stays.
  */
final case class WriteStep(sql: String, check: WriteCheck)

enum WriteCheck:
  /** The roots' statement: one row `[id, version, generated columns…]` per root written. No row: stale; fewer rows
    * than roots: a stale root of `saveAll`.
    */
  case Roots
  /** As many rows as the JSON array of the write's parameter `param` (from 0) has elements. */
  case Count(param: Int)
  /** No check. */
  case Unchecked
  /** As `Count`, and each row is `[id, generated columns…]` of an inserted element: part of the save's answer (1.1,
    * WP3).
    */
  case Answered(param: Int)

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
  /** Whole roots, one per distinct value of `distinct` (1.1, D3; PostgreSQL's `distinct on`): of each group the first in
    * `sorts`, the result ordered by `distinct`, then `sorts`. A dialect without `distinct on` keeps the first row by
    * `row_number()`. New in 1.1, so concrete here: a compiler of 1.0 does not have it.
    */
  def distinctRoots(row: String, distinct: Seq[Expr[?]], preds: Seq[Pred], sorts: Seq[Sort], limit: Option[Int],
                    offset: Option[Int]): Compiled =
    throw new UnsupportedOperationException(s"${getClass.getName} has no distinctOn (1.1)")
  /** How many distinct values of `distinct` the matching roots have (`count` of a `distinctOn` query). */
  def distinctCount(distinct: Seq[Expr[?]], preds: Seq[Pred]): Compiled =
    throw new UnsupportedOperationException(s"${getClass.getName} has no distinctOn (1.1)")
  /** A projection with conditions on its groups (1.1, WP15): `having`. New in 1.1, so concrete here. */
  def projectionHaving(select: Expr[?], preds: Seq[Pred], groups: Seq[Expr[?]], having: Seq[Pred], sorts: Seq[Sort],
                       limit: Option[Int], offset: Option[Int], extra: Vector[EntityMapping] = Vector.empty): (Compiled, Vector[Option[Codec]]) =
    if having.isEmpty then projection(select, preds, groups, sorts, limit, offset, extra)
    else throw new UnsupportedOperationException(s"${getClass.getName} has no having (1.1)")
  /** The pairs `[root id, element id]` of the root's owned collection `collection` that match (1.1, WP15, D-S5;
    * F-UP12): the root at slot 0, the element at slot 1. New in 1.1, so concrete here.
    */
  def elementPairs(collection: CollectionMapping, preds: Seq[Pred], sorts: Seq[Sort], limit: Option[Int], offset: Option[Int]): Compiled =
    throw new UnsupportedOperationException(s"${getClass.getName} has no element statements (1.1)")
  /** A bulk update of the matching elements of `collection`, the versions of their roots raised: statements to run in
    * one transaction, the last answering the count (1.1, WP15, D-S5).
    */
  def elementUpdate(collection: CollectionMapping, assigns: Seq[Assign], preds: Seq[Pred]): Vector[Compiled] =
    throw new UnsupportedOperationException(s"${getClass.getName} has no element statements (1.1)")
  /** A bulk delete of the matching elements of an owned set, the versions of their roots raised (1.1, WP15, D-S5). */
  def elementDelete(collection: CollectionMapping, preds: Seq[Pred]): Vector[Compiled] =
    throw new UnsupportedOperationException(s"${getClass.getName} has no element statements (1.1)")
  /** `select 1` of a row of `table` whose `column` names `id`, with the tenant's condition where `tenant` (1.1, WP22,
    * G10): `Session.isReferenced`. New in 1.1, so concrete here.
    */
  def probe(table: String, column: String, tenant: Boolean, id: String): Compiled =
    throw new UnsupportedOperationException(s"${getClass.getName} has no probe (1.1)")
  /** The same with the space's condition where `space` (8.1.1). New in 2.1, so concrete here. */
  def probe(table: String, column: String, tenant: Boolean, space: Boolean, id: String): Compiled =
    if !space then probe(table, column, tenant, id)
    else throw new UnsupportedOperationException(s"${getClass.getName} has no probe of a space's table (2.1)")
  /** The row of a joined query (`Query2`): the two sources' rows as one JSON array, in the dialect's function (1.1). */
  def pairRow(a: String, b: String): String = s"json_build_array($a, $b)"
  /** The roots a locking query locks (1.1, WP15): `<id>:<version>` per row in the query's order, the root rows locked by
    * the statement as `wait` says. The roots are loaded by a second statement, after the locks (4.5, E-O3).
    */
  def lockedIds(preds: Seq[Pred], sorts: Seq[Sort], limit: Option[Int], offset: Option[Int],
                wait: com.anjunar.scalaee.orm.LockWait, shared: Boolean = false): Compiled =
    throw new UnsupportedOperationException(s"${getClass.getName} has no locking queries (1.1)")

/** PostgreSQL 15 and later, the ORM's dialect since draft 0.2 (11): one statement per save with its assertion inside
  * (5.4), parameters as text cast in the statement (`$1::jsonb`), SQLSTATEs for failures.
  */
private[orm] object PostgresDialect extends Dialect:
  def name: String = "postgresql"

  // a tenant filter named twice by a fragment is still inlined, so the table's indexes serve it
  override def filterCte: String = "as not materialized"

  override def lockWait(wait: com.anjunar.scalaee.orm.LockWait): String = wait match
    case com.anjunar.scalaee.orm.LockWait.NoWait     => " nowait"
    case com.anjunar.scalaee.orm.LockWait.SkipLocked => " skip locked"
    case _                                           => ""

  override def lockTimeout: Option[(String, String)] =
    Some(("select current_setting('lock_timeout')", "select set_config('lock_timeout', $1, true)"))

  override def begin(options: com.anjunar.scalaee.orm.TransactionOptions): Vector[String] = begin(options, TransactionTimeout)

  // 1.1, WP10 (docs/uow/design.md 2.3): the isolation level first, then read-only, then PostgreSQL's own time-out
  override def begin(options: com.anjunar.scalaee.orm.TransactionOptions, server: => Int): Vector[String] =
    import com.anjunar.scalaee.orm.Isolation
    options.isolation.map {
      case Isolation.ReadCommitted  => "set transaction isolation level read committed"
      case Isolation.RepeatableRead => "set transaction isolation level repeatable read"
      case Isolation.Serializable   => "set transaction isolation level serializable"
    }.toVector ++
      (if options.readOnly then Vector("set transaction read only") else Vector.empty) ++
      options.timeout.map { t =>
        val ms = math.max(1L, t.toMillis)
        if server >= TransactionTimeout then s"set local transaction_timeout = '${ms}ms'"
        else
          // before 17: no statement and no pause between two may take longer than the whole transaction; a stricter
          // limit the application set already stays
          "select set_config(s.name, '" + ms + "ms', true) from (values ('statement_timeout'), ('idle_in_transaction_session_timeout')) as s(name) " +
            "where current_setting(s.name)::interval = interval '0' or current_setting(s.name)::interval > interval '" + ms + " ms'"
      }.toVector

  /** The first version with `transaction_timeout`. */
  private final val TransactionTimeout = 17

  def statements(root: EntityMapping, locales: Seq[String]): AggregateStatements = new PostgresStatements(root, locales)

  def compiler(root: EntityMapping, locales: Seq[String]): QueryCompiler = new PostgresQueryCompiler(root, locales)

  def bind(sql: String, params: Int): (String, Boolean, Boolean) = Statements.bind(sql, params)

  def placeholder(i: Int): String = "$" + i
  override def uuidPlaceholder(i: Int): String = placeholder(i) + "::uuid"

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
    case "22004" => FailureKind.AssertionFailed // null_value_not_allowed, by the save's assertion (5.4)
    case "23503" => FailureKind.ForeignKey
    case "23505" => FailureKind.Unique
    case "55P03" => FailureKind.LockNotAvailable // lock_not_available: NOWAIT, lock_timeout
    case _       => FailureKind.Other

  def create(schema: SchemaDef): Vector[String] = schema.create

  def dropTable(table: String): String = s"drop table if exists ${Mapping.quote(table)} cascade"
