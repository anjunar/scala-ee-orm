package com.anjunar.scalaee.orm.ddl

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.{Database, DatabaseError}
import com.anjunar.scalaee.orm.core.{SchemaDef, TableDef}
import com.anjunar.scalaee.orm.core.Mapping.quote
import com.anjunar.scalaee.orm.spi.{DbConnection, SqlFailure}
import com.anjunar.scalaee.reflection.ClassDescriptor

/** What a migration may do beyond the safe and locking changes (14.6).
  *
  * @param approvals            the destructive changes allowed, by what they name: `drop:orders`, `drop:orders.note`
  * @param adoptExisting        a database whose tables exist without a history is recorded as revision 1 as it is,
  *                             without DDL (an application that started on ORM 1.0; check it with `validate` first)
  * @param acceptManualMigration the target's fingerprint, after a manual migration of what the manager refuses: the
  *                             revision is recorded without DDL
  * @param discardIfBlocked     the data are a cache (the browser, 14.5): a refused or unapproved change drops the
  *                             model's tables and creates the target's instead of failing
  */
final case class MigrationOptions(
    approvals: Set[String] = Set.empty,
    adoptExisting: Boolean = false,
    acceptManualMigration: Option[String] = None,
    discardIfBlocked: Boolean = false
)

enum MigrationStatus:
  case NoChange, Created, Migrated, Adopted, ManuallyMigrated, Discarded

/** What a migration would do, or did: its status, the revision it is or would record, the changes, the statements, and
  * what blocks it (refused changes, missing approvals, required columns for tables with rows).
  */
final case class MigrationPlan(
    status: MigrationStatus,
    revision: Int,
    fingerprint: String,
    ops: Vector[Op],
    statements: Vector[String],
    blockers: Vector[String]
):
  def blocked: Boolean = blockers.nonEmpty
  override def toString: String =
    (s"$status, revision $revision" +: (ops.map(o => s"  ${o.risk} ${o.describe}") ++ blockers.map("  BLOCKED " + _)))
      .mkString("\n")

/** The migration cannot run as asked; nothing was changed. */
final class MigrationRefused(val plan: MigrationPlan)
    extends RuntimeException(s"the schema migration is blocked; nothing was changed:\n$plan")

/** The history does not hold together: a gap in the revisions, or a model whose fingerprint is not the recorded one. */
final class HistoryBroken(message: String) extends RuntimeException(message)

/** The ORM DDL manager (14.6; after the application's `hibernate-ddl-manager`): the schema of the mapping's roots,
  * migrated from the last applied model, which the history table `orm_schema_history` keeps with every revision, its
  * fingerprint chained to the one before. One transaction holds the lock, the DDL and the history's new row. Runs over
  * the database's `ConnectionSource` on every platform; `backend` is the database's (`DdlBackend.postgresql`,
  * `Sqlite.ddl`).
  *
  * {{{
  * new DdlManager(db).migrate(MigrationOptions(approvals = Set("drop:orders.note")), Reflection.of[Order], …)
  * }}}
  *
  * Not yet: backfills for a required column of a table with rows (such a column is a blocker), and a hook in code per
  * revision (asked of the owner, 14.6).
  */
final class DdlManager(db: Database, backend: DdlBackend = DdlBackend.postgresql):
  require(backend.name == db.dialect.name, s"the backend ${backend.name} is not the database's dialect ${db.dialect.name}")
  import DdlManager.History

  /** What `migrate` would do now, read without a lock and without a change. */
  def preview(options: MigrationOptions, roots: ClassDescriptor[?]*): MigrationPlan =
    val c = db.source.lease()
    try decide(c, db.schema(roots*), options)
    finally c.release(false)

  def preview(roots: ClassDescriptor[?]*): MigrationPlan = preview(MigrationOptions(), roots*)

  /** Migrates to the mapping's schema, or throws [[MigrationRefused]] and changes nothing. */
  def migrate(options: MigrationOptions, roots: ClassDescriptor[?]*): MigrationPlan =
    val target = db.schema(roots*)
    val c      = db.source.lease()
    var broken = false
    try
      backend.beforeTransaction(c)
      try
        c.begin()
        try
          backend.lock.foreach(l => c.query(l, Nil))
          val plan = decide(c, target, options)
          if plan.blocked then throw new MigrationRefused(plan)
          if plan.status != MigrationStatus.NoChange then
            for s <- plan.statements do run(c, s)
            run(c, DdlManager.historyDdl)
            val p = (1 to 6).map(db.dialect.placeholder)
            run(c, s"insert into $History (revision, previous_fingerprint, fingerprint, model, statements, applied_at) " +
              s"values (${p.mkString(", ")})",
              Seq(plan.revision.toString, previousFingerprint(c), plan.fingerprint, Model.encode(target),
                Json.Arr(plan.statements.map(Json.Str(_))).render, java.time.Instant.now().toString))
            backend.check(c)
          c.commit()
          plan
        catch
          case t: Throwable =>
            try c.rollback() catch case _: Throwable => broken = true
            throw t
      finally backend.afterTransaction(c)
    finally c.release(broken)

  def migrate(roots: ClassDescriptor[?]*): MigrationPlan = migrate(MigrationOptions(), roots*)

  /** The applied revisions, oldest first: (revision, fingerprint, model). */
  def history(): Vector[(Int, String, SchemaDef)] =
    val c = db.source.lease()
    try readHistory(c).map((r, f, _, m) => (r, f, Model.decode(m)))
    finally c.release(false)

  private def run(c: DbConnection, sql: String, params: Seq[String] = Nil): Vector[String | Null] =
    try c.query(sql, params)
    catch case f: SqlFailure => throw new DatabaseError(f.sqlState, s"${f.getMessage} in: $sql", f)

  /** (revision, fingerprint, previous fingerprint, model) of every row, checked: revisions 1 to n, each model's
    * fingerprint the recorded one, each previous fingerprint the one before.
    */
  private def readHistory(c: DbConnection): Vector[(Int, String, String, String)] =
    if !backend.tables(c).contains(History) then Vector.empty
    else
      def column(e: String) = run(c, s"select $e from $History order by revision")
      val revs   = column("revision").map(_.nn.toInt)
      val fps    = column("fingerprint").map(_.nn)
      val prevs  = column("coalesce(previous_fingerprint, '')").map(_.nn)
      val models = column("model").map(_.nn)
      val rows   = revs.indices.map(i => (revs(i), fps(i), prevs(i), models(i))).toVector
      for ((r, f, p, m), i) <- rows.zipWithIndex do
        if r != i + 1 then throw new HistoryBroken(s"$History: revision ${i + 1} is missing (found $r)")
        if Sha256.hex(m) != f then throw new HistoryBroken(s"$History: the model of revision $r does not have its recorded fingerprint")
        if p != (if i == 0 then "" else rows(i - 1)._2) then throw new HistoryBroken(s"$History: revision $r does not follow revision ${i}")
      rows

  private def previousFingerprint(c: DbConnection): String | Null =
    readHistory(c).lastOption.map(_._2).orNull

  private def decide(c: DbConnection, target: SchemaDef, options: MigrationOptions): MigrationPlan =
    val fp      = Model.fingerprint(target)
    val history = readHistory(c)
    val tables  = backend.tables(c) - History
    val next    = history.size + 1
    def create(status: MigrationStatus, drops: Vector[String]): MigrationPlan =
      val ops = Planner(SchemaDef(Vector.empty), target).ops
      MigrationPlan(status, next, fp, ops, drops ++ backend.render(ops, SchemaDef(Vector.empty), target), Vector.empty)
    def dropsOf(names: Iterable[String]): Vector[String] = names.toVector.reverse.map(db.dialect.dropTable)

    if history.isEmpty then
      val existing = target.tables.map(_.name).filter(tables.contains)
      if existing.isEmpty then create(MigrationStatus.Created, Vector.empty)
      else if options.adoptExisting then MigrationPlan(MigrationStatus.Adopted, 1, fp, Vector.empty, Vector.empty, Vector.empty)
      else if options.discardIfBlocked then create(MigrationStatus.Discarded, dropsOf(existing))
      else MigrationPlan(MigrationStatus.Created, 1, fp, Vector.empty, Vector.empty,
        Vector(s"the tables ${existing.mkString(", ")} exist without a history: adopt them (adoptExisting) after checking them"))
    else
      val (_, lastFp, _, lastModel) = history.last
      if lastFp == fp then MigrationPlan(MigrationStatus.NoChange, history.size, fp, Vector.empty, Vector.empty, Vector.empty)
      else if options.acceptManualMigration.contains(fp) then
        MigrationPlan(MigrationStatus.ManuallyMigrated, next, fp, Vector.empty, Vector.empty, Vector.empty)
      else
        val previous = Model.decode(lastModel)
        val plan     = Planner(previous, target)
        val renamed  = plan.ops.collect { case Op.RenameTable(from, to) => to -> from }.toMap
        val created  = plan.ops.collect { case Op.CreateTable(t) => t.name }.toSet
        val required = plan.ops.collect {
          case Op.AddColumn(t, col) if !col.nullable && col.default.isEmpty && !created(t) &&
              run(c, s"select count(*) from ${quote(renamed.getOrElse(t, t))}").head.nn.toLong > 0 =>
            s"$t.${col.name}: a required column for a table with rows needs a backfill, which the manager does not yet have (14.6)"
        }
        val missing  = plan.ops.flatMap(_.approval).filterNot(options.approvals.contains).map(a => s"needs the approval $a")
        val blockers = plan.refusals.map(_.toString) ++ missing ++ required
        if blockers.nonEmpty && options.discardIfBlocked then
          create(MigrationStatus.Discarded, dropsOf(previous.tables.map(_.name).filter(tables.contains)))
        else
          MigrationPlan(MigrationStatus.Migrated, next, fp, plan.ops, backend.render(plan.ops, previous, target), blockers)

object DdlManager:
  /** The history table, in the database's schema beside the mapping's tables. */
  val History = "orm_schema_history"

  val historyDdl: String =
    s"create table if not exists $History (revision integer primary key, previous_fingerprint text, " +
      "fingerprint text not null, model text not null, statements text not null, applied_at text not null)"
