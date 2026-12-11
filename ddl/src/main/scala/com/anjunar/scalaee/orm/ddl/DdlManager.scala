package com.anjunar.scalaee.orm.ddl

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.{Database, DatabaseError}
import com.anjunar.scalaee.orm.core.{SchemaDef, TableDef}
import com.anjunar.scalaee.orm.core.Mapping.quote
import com.anjunar.scalaee.orm.spi.{DbConnection, SqlFailure}
import com.anjunar.scalaee.reflection.ClassDescriptor

/** The migration options of an application, for the build's `ormMigrationPreview` (1.1, WP4): an object that extends it
  * and is described by Reflection, named by the setting `ormMigrationSettings`, lets the preview plan with the same
  * approvals, backfills and hooks as the application's own migration. The application passes `options` to
  * `DdlManager.migrate` itself. `@reflect` is inherited: a module with Reflection's plugin describes the object.
  */
@com.anjunar.scalaee.reflection.annotation.reflect
trait MigrationSettings:
  def options: MigrationOptions
/** What a migration may do beyond the safe and locking changes (14.6).
  *
  * @param approvals            the destructive changes allowed, by what they name: `drop:orders`, `drop:orders.note`
  * @param adoptExisting        a database whose tables exist without a history is recorded as revision 1 as it is,
  *                             without DDL (an application that started on ORM 1.0; check it with `validate` first)
  * @param acceptManualMigration the target's fingerprint, after a manual migration of what the manager refuses: the
  *                             revision is recorded without DDL
  * @param discardIfBlocked     the data are a cache (the browser, 14.5): a refused or unapproved change drops the
  *                             model's tables and creates the target's instead of failing
  * @param backfills            the values of columns that become required ([[Backfill]])
  * @param hooks                code for data changes a backfill cannot express ([[Hook]])
  * @param checkLive            the live database is checked against the last applied model (against the target for an
  *                             adoption or a manual migration, [[Drift]]); a difference blocks the migration
  * @param extraIndexes         indexes the live database has beyond the model's are no drift (1.1, WP13)
  */
final case class MigrationOptions(
    approvals: Set[String] = Set.empty,
    adoptExisting: Boolean = false,
    acceptManualMigration: Option[String] = None,
    discardIfBlocked: Boolean = false,
    backfills: Seq[Backfill] = Nil,
    hooks: Seq[Hook] = Nil,
    checkLive: Boolean = true,
    extraIndexes: Boolean = false
)

enum MigrationStatus:
  case NoChange, Created, Migrated, Adopted, ManuallyMigrated, Discarded

/** What a migration would do, or did: its status, the revision it is or would record, the changes, the statements, the
  * backfills and hooks it records (`steps`: `backfill <id>`, `hook <id>`, `hook <id> skipped`), and what blocks it
  * (refused changes, missing approvals, required columns without a backfill, changed backfills or hooks).
  */
final case class MigrationPlan(
    status: MigrationStatus,
    revision: Int,
    fingerprint: String,
    ops: Vector[Op],
    statements: Vector[String],
    blockers: Vector[String],
    steps: Vector[String] = Vector.empty,
    afterHooks: Vector[String] = Vector.empty
):
  def blocked: Boolean = blockers.nonEmpty
  override def toString: String =
    (s"$status, revision $revision" +: (ops.map(o => s"  ${o.risk} ${o.describe}") ++ steps.map("  STEP " + _) ++
      blockers.map("  BLOCKED " + _))).mkString("\n")

/** The migration cannot run as asked; nothing was changed. */
final class MigrationRefused(val plan: MigrationPlan)
    extends RuntimeException(s"the schema migration is blocked; nothing was changed:\n$plan")

/** The history does not hold together: a gap in the revisions, or a model whose fingerprint is not the recorded one. */
final class HistoryBroken(message: String) extends RuntimeException(message)

/** The ORM DDL manager (14.6; after the application's `hibernate-ddl-manager`): the schema of the mapping's roots,
  * migrated from the last applied model, which the history table `orm_schema_history` keeps with every revision, its
  * fingerprint chained to the one before, and the backfills and hooks it ran. One transaction holds the lock, the DDL,
  * the backfills, the hooks and the history's new row. Runs over the database's `ConnectionSource` on every platform;
  * `backend` is the database's (`DdlBackend.postgresql`, `Sqlite.ddl`).
  *
  * {{{
  * new DdlManager(db).migrate(MigrationOptions(approvals = Set("drop:orders.note")), Reflection.of[Order], …)
  * }}}
  */
final class DdlManager(db: Database, backend: DdlBackend = DdlBackend.postgresql):
  require(backend.name == db.dialect.name, s"the backend ${backend.name} is not the database's dialect ${db.dialect.name}")
  import DdlManager.History

  /** What `migrate` would do now, read without a lock and without a change. */
  def preview(options: MigrationOptions, roots: ClassDescriptor[?]*): MigrationPlan =
    val c = db.source.lease()
    try decide(c, db.schema(roots*), options).plan
    finally c.release(false)

  def preview(roots: ClassDescriptor[?]*): MigrationPlan = preview(MigrationOptions(), roots*)

  /** Migrates to the mapping's schema, or throws [[MigrationRefused]] and changes nothing. */
  def migrate(options: MigrationOptions, roots: ClassDescriptor[?]*): MigrationPlan =
    val target = db.schema(roots*)
    val c      = db.source.lease()
    var broken = false
    val model  = target
    try
      backend.beforeTransaction(c)
      try
        c.begin()
        try
          backend.lock.foreach(l => c.query(l, Nil))
          val d    = decide(c, target, options)
          val plan = d.plan
          if plan.blocked then throw new MigrationRefused(plan)
          if plan.status != MigrationStatus.NoChange then
            for s <- plan.statements do run(c, s)
            val ctx = new HookContext:
              def revision: Int                = plan.revision
              def dialect: String              = db.dialect.name
              def previous: SchemaDef          = d.previous
              def target: SchemaDef            = model
              def placeholder(i: Int): String  = db.dialect.placeholder(i)
              def execute(sql: String, params: String*): Vector[String | Null] = run(c, sql, params)
            for h <- d.run do h.run(ctx)
            for s <- plan.afterHooks do run(c, s)
            run(c, DdlManager.historyDdl)
            val p = (1 to 7).map(db.dialect.placeholder)
            run(c, s"insert into $History (revision, previous_fingerprint, fingerprint, model, statements, steps, applied_at) " +
              s"values (${p.mkString(", ")})",
              Seq(plan.revision.toString, d.lastFingerprint.orNull, plan.fingerprint, Model.encode(target),
                Json.Arr((plan.statements ++ plan.afterHooks).map(Json.Str(_))).render, Json.Arr(d.record).render, java.time.Instant.now().toString))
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

  /** Records the database's tables as they are as revision 1, without DDL (1.1, WP18): the schema another tool left
    * (Hibernate's), read from the catalogue (`DdlBackend.live`), so that the next `migrate` plans the move from it to
    * the mapping's model and runs the move's hooks. Only without a history; answers the adoption.
    */
  def adoptLive(): MigrationPlan =
    val c      = db.source.lease()
    var broken = false
    try
      backend.beforeTransaction(c)
      try
        c.begin()
        try
          backend.lock.foreach(l => c.query(l, Nil))
          if readHistory(c).nonEmpty then throw new IllegalStateException(s"$History has revisions: adoptLive only starts a history")
          val live = SchemaDef(backend.live(c).tables.filterNot(_.name == History))
          val fp   = Model.fingerprint(live)
          run(c, DdlManager.historyDdl)
          val p = (1 to 7).map(db.dialect.placeholder)
          run(c, s"insert into $History (revision, previous_fingerprint, fingerprint, model, statements, steps, applied_at) " +
            s"values (${p.mkString(", ")})",
            Seq("1", null, fp, Model.encode(live), "[]", "[]", java.time.Instant.now().toString))
          c.commit()
          MigrationPlan(MigrationStatus.Adopted, 1, fp, Vector.empty, Vector.empty, Vector.empty)
        catch
          case t: Throwable =>
            try c.rollback() catch case _: Throwable => broken = true
            throw t
      finally backend.afterTransaction(c)
    finally c.release(broken)

  /** The applied revisions, oldest first: (revision, fingerprint, model). */
  def history(): Vector[(Int, String, SchemaDef)] =
    val c = db.source.lease()
    try readHistory(c).map(r => (r.revision, r.fingerprint, Model.decode(r.model)))
    finally c.release(false)

  /** The tables of the database's schema, the history's included (1.1, WP22): whether a database without a history is
    * empty, before a start refuses to adopt a schema another tool left.
    */
  def tables(): Set[String] =
    val c = db.source.lease()
    try backend.tables(c)
    finally c.release(false)

  /** The backfills and hooks the history records, oldest first: (revision, `backfill <id>` or `hook <id>`, checksum,
    * whether it ran; a hook in a created, adopted or discarded schema is recorded as not run).
    */
  def steps(): Vector[(Int, String, String, Boolean)] =
    val c = db.source.lease()
    try readHistory(c).flatMap(r => r.steps.map(s => (r.revision, s"${s.kind} ${s.id}", s.checksum, s.ran)))
    finally c.release(false)

  /** What differs between the live database and the last applied model (empty without a history), [[Drift]]. */
  def drift(extraIndexes: Boolean = false): Vector[String] =
    val c = db.source.lease()
    try readHistory(c).lastOption.fold(Vector.empty)(r => driftOf(c, Model.decode(r.model), extraIndexes))
    finally c.release(false)

  private def driftOf(c: DbConnection, model: SchemaDef, extraIndexes: Boolean): Vector[String] =
    Drift(backend.comparable(model), backend.live(c), extraIndexes)

  private def run(c: DbConnection, sql: String, params: Seq[String] = Nil): Vector[String | Null] =
    try c.query(sql, params)
    catch case f: SqlFailure => throw new DatabaseError(f.sqlState, s"${f.getMessage} in: $sql", f)

  private final case class Step(kind: String, id: String, checksum: String, ran: Boolean)
  private final case class Row(revision: Int, fingerprint: String, previous: String, model: String, steps: Vector[Step])

  /** Every row, checked: revisions 1 to n, each model's fingerprint the recorded one, each previous fingerprint the one
    * before.
    */
  private def readHistory(c: DbConnection): Vector[Row] =
    if !backend.tables(c).contains(History) then Vector.empty
    else
      def column(e: String) = run(c, s"select $e from $History order by revision")
      val revs   = column("revision").map(_.nn.toInt)
      val fps    = column("fingerprint").map(_.nn)
      val prevs  = column("coalesce(previous_fingerprint, '')").map(_.nn)
      val models = column("model").map(_.nn)
      val steps  = column("steps").map(s => decodeSteps(s.nn))
      val rows   = revs.indices.map(i => Row(revs(i), fps(i), prevs(i), models(i), steps(i))).toVector
      for (r, i) <- rows.zipWithIndex do
        if r.revision != i + 1 then throw new HistoryBroken(s"$History: revision ${i + 1} is missing (found ${r.revision})")
        if Sha256.hex(r.model) != r.fingerprint then
          throw new HistoryBroken(s"$History: the model of revision ${r.revision} does not have its recorded fingerprint")
        if r.previous != (if i == 0 then "" else rows(i - 1).fingerprint) then
          throw new HistoryBroken(s"$History: revision ${r.revision} does not follow revision $i")
      rows

  private def encodeStep(s: Step): Json =
    new Json.Obj(Vector("kind" -> Json.Str(s.kind), "id" -> Json.Str(s.id), "checksum" -> Json.Str(s.checksum), "ran" -> Json.Bool(s.ran)))

  private def decodeSteps(text: String): Vector[Step] = Json.parse(text) match
    case Json.Arr(xs) => xs.collect { case o: Json.Obj =>
        def str(k: String) = o.get(k) match
          case Some(Json.Str(v)) => v
          case other             => throw new HistoryBroken(s"$History: a step's $k is $other")
        Step(str("kind"), str("id"), str("checksum"), o.get("ran").contains(Json.Bool(true)))
      }
    case other => throw new HistoryBroken(s"$History: steps are $other")

  /** A revision's statements around its hooks (WP18): before them the additions, a filled column added nullable and a
    * converted one renamed and added anew; after them the drops and the `not null` of what the hooks filled.
    */
  private def phased(ops: Vector[Op], previous: SchemaDef, target: SchemaDef, fills: Map[(String, String), Fill],
      hookFills: Set[(String, String)], converts: Set[(String, String)]): (Vector[String], Vector[String]) =
    def required(t: String, col: String) = target.table(t).flatMap(_.columns.find(_.name == col)).exists(!_.nullable)
    def onConverted(t: String, col: String) = converts((t, col))
    val early = ops.flatMap {
      case _: Op.DropTable | _: Op.DropColumn                     => None
      case Op.AddColumn(t, c) if hookFills((t, c.name))           => Some(Op.AddColumn(t, c.copy(nullable = true)))
      case Op.SetNotNull(t, c) if hookFills((t, c))               => None
      case Op.SetNotNull(t, c) if onConverted(t, c)               => None
      case Op.DropNotNull(t, c) if onConverted(t, c)              => None
      case Op.SetDefault(t, c, _) if onConverted(t, c)            => None
      case o                                                      => Some(o)
    }
    val lateOps = ops.filter {
      case _: Op.DropTable | _: Op.DropColumn => true
      case _                                  => false
    }
    val filledRequired = ops.collect {
      case Op.AddColumn(t, c) if hookFills((t, c.name)) && !c.nullable => Op.SetNotNull(t, c.name)
      case o @ Op.SetNotNull(t, c) if hookFills((t, c))                 => o
    }
    val conv = converts.toVector.sorted
    val convertBefore = conv.flatMap { (t, col) =>
      val c = target.table(t).flatMap(_.columns.find(_.name == col)).get
      Vector(s"alter table ${quote(t)} rename column ${quote(col)} to ${quote(DdlManager.oldColumn(col))}") ++
        backend.render(Vector(Op.AddColumn(t, c.copy(nullable = true))), previous, target)
    }
    val convertAfter = conv.flatMap { (t, col) =>
      Vector(s"alter table ${quote(t)} drop column ${quote(DdlManager.oldColumn(col))}") ++
        (if required(t, col) then backend.render(Vector(Op.SetNotNull(t, col)), previous, target) else Vector.empty)
    }
    (backend.releases(early, lateOps, previous) ++ backend.render(early, previous, target, fills) ++ convertBefore,
      backend.render(filledRequired, previous, target) ++ convertAfter ++ backend.render(lateOps, previous, target))

  /** A plan and what carries it out: the previous model, the backfills' values, the hooks to run, the steps to record. */
  private final case class Decision(plan: MigrationPlan, previous: SchemaDef, lastFingerprint: Option[String],
      fills: Map[(String, String), Fill], run: Vector[Hook], record: Vector[Json])

  private def decide(c: DbConnection, target: SchemaDef, options: MigrationOptions): Decision =
    val fp       = Model.fingerprint(target)
    val history  = readHistory(c)
    val tables   = backend.tables(c) - History
    val next     = history.size + 1
    val recorded = history.flatMap(_.steps).map(s => (s.kind, s.id) -> s.checksum).toMap
    val lastFp   = history.lastOption.map(_.fingerprint)
    val empty    = SchemaDef(Vector.empty)

    // backfills and hooks recorded with another checksum: a changed one needs a new id
    val changed =
      options.backfills.collect { case b if recorded.get(("backfill", b.id)).exists(_ != b.checksum) => s"backfill ${b.id}" } ++
        options.hooks.collect { case h if recorded.get(("hook", h.id)).exists(_ != h.checksum) => s"hook ${h.id}" }
    val changedBlockers = changed.toVector.map(s => s"$s was recorded with another checksum: a changed step needs a new id (14.6)")
    val pending = options.hooks.toVector.filterNot(h => recorded.contains(("hook", h.id)))
    def hooks(ran: Boolean): (Vector[String], Vector[Json]) =
      (pending.map(h => s"hook ${h.id}${if ran then "" else " skipped"}"),
        pending.map(h => encodeStep(Step("hook", h.id, h.checksum, ran))))

    def plain(status: MigrationStatus, revision: Int, ops: Vector[Op], statements: Vector[String], previous: SchemaDef,
        ran: Boolean): Decision =
      val (steps, record) = hooks(ran)
      // a discarded schema starts anew: its recorded steps no longer matter
      val blockers = if status == MigrationStatus.Discarded then Vector.empty else changedBlockers
      Decision(MigrationPlan(status, revision, fp, ops, statements, blockers, steps), previous, lastFp, Map.empty,
        if ran then pending else Vector.empty, record)
    def create(status: MigrationStatus, drops: Vector[String]): Decision =
      val ops = Planner(empty, target).ops
      plain(status, next, ops, drops ++ backend.render(ops, empty, target), empty, ran = false)
    def dropsOf(names: Iterable[String]): Vector[String] = names.toVector.reverse.map(db.dialect.dropTable)
    /** The live database against `model`, as blockers. */
    def live(model: SchemaDef, what: String): Vector[String] =
      if !options.checkLive then Vector.empty
      else driftOf(c, model, options.extraIndexes).map(d => s"the database differs from $what: $d (checkLive = false skips the check)")
    def withLive(d: Decision, model: SchemaDef, what: String): Decision =
      val drift = live(model, what)
      if drift.isEmpty then d else d.copy(plan = d.plan.copy(blockers = d.plan.blockers ++ drift))

    if history.isEmpty then
      val existing = target.tables.map(_.name).filter(tables.contains)
      if existing.isEmpty then create(MigrationStatus.Created, Vector.empty)
      else if options.adoptExisting then
        withLive(plain(MigrationStatus.Adopted, 1, Vector.empty, Vector.empty, empty, ran = false), target, "the model it adopts")
      else if options.discardIfBlocked then create(MigrationStatus.Discarded, dropsOf(existing))
      else
        val d = plain(MigrationStatus.Created, 1, Vector.empty, Vector.empty, empty, ran = false)
        d.copy(plan = d.plan.copy(blockers = d.plan.blockers :+
          s"the tables ${existing.mkString(", ")} exist without a history: adopt them (adoptExisting) after checking them"))
    else
      val last     = history.last
      val previous = Model.decode(last.model)
      val lastRevision = s"revision ${history.size}"
      if last.fingerprint == fp then
        if pending.isEmpty then
          withLive(plain(MigrationStatus.NoChange, history.size, Vector.empty, Vector.empty, previous, ran = true), previous, lastRevision)
        else // hooks alone
          withLive(plain(MigrationStatus.Migrated, next, Vector.empty, Vector.empty, previous, ran = true), previous, lastRevision)
      else if options.acceptManualMigration.contains(fp) then
        withLive(plain(MigrationStatus.ManuallyMigrated, next, Vector.empty, Vector.empty, previous, ran = true), target,
          "the manually migrated model")
      else
        val plan    = Planner(previous, target)
        val renamed = plan.ops.collect { case Op.RenameTable(from, to) => to -> from }.toMap
        val created = plan.ops.collect { case Op.CreateTable(t) => t.name }.toSet
        def oldTable(t: String): String = renamed.getOrElse(t, t)
        /** The previous name of the target's column `t.col`. */
        def oldColumn(t: String, col: String): String =
          val tc = target.table(t).flatMap(_.columns.find(_.name == col))
          previous.table(oldTable(t)).flatMap(_.columns.find(o => tc.exists(x => x.id.isDefined && x.id == o.id) || o.name == col))
            .fold(col)(_.name)
        def count(sql: String): Long = run(c, sql).head.nn.toLong
        val usable = options.backfills.filterNot(b => recorded.contains(("backfill", b.id)))
        // the columns that need a value: new required ones of tables with rows, and ones set not null that hold nulls
        val needs = plan.ops.collect {
          case Op.AddColumn(t, col) if !col.nullable && col.default.isEmpty && !created(t) &&
              count(s"select count(*) from ${quote(oldTable(t))}") > 0 => (t, col.name, "a required column for a table with rows")
          case Op.SetNotNull(t, col)
              if count(s"select count(*) from ${quote(oldTable(t))} where ${quote(oldColumn(t, col))} is null") > 0 =>
            (t, col, "set not null, and rows hold null")
        }
        // hooks that move data (WP18): what they fill needs no backfill, what they convert is no refusal
        val hookFills    = pending.flatMap(_.fills).toSet
        val hookConverts = pending.flatMap(_.converts).toSet
        val convertProblems = hookConverts.toVector.sorted.flatMap { (t, col) =>
          if target.table(t).forall(!_.columns.exists(_.name == col)) then Vector(s"a hook converts $t.$col, which is not in the model")
          else if previous.table(oldTable(t)).forall(!_.columns.exists(_.name == oldColumn(t, col))) then
            Vector(s"a hook converts $t.$col, which is not in the previous revision")
          else Vector.empty
        }
        val onlyPostgres =
          if (hookFills.nonEmpty || hookConverts.nonEmpty) && backend.name != "postgresql" then
            Vector("hooks that fill or convert columns run on PostgreSQL only (WP18)")
          else Vector.empty
        val hookMissing = pending.flatMap(h => h.approvals.filterNot(options.approvals.contains).map(a => s"hook ${h.id} needs the approval $a"))
        val refusals = plan.refusals.filterNot(r => hookConverts.exists((t, col) => r.subject == s"$t.$col"))
        val used    = needs.flatMap((t, col, _) => usable.find(b => b.table == t && b.column == col).map(b => (t, col) -> b)).toMap
        val unfilled = needs.collect { case (t, col, why) if !used.contains((t, col)) && !hookFills((t, col)) =>
          s"$t.$col: $why needs a backfill (MigrationOptions.backfills, 14.6)" }
        val missing  = plan.ops.flatMap(_.approval).filterNot(options.approvals.contains).map(a => s"needs the approval $a")
        val blockers = refusals.map(_.toString) ++ missing ++ hookMissing ++ convertProblems ++ onlyPostgres ++ unfilled ++
          changedBlockers ++ live(previous, lastRevision)
        if blockers.nonEmpty && options.discardIfBlocked then
          create(MigrationStatus.Discarded, dropsOf(previous.tables.map(_.name).filter(tables.contains)))
        else
          val fills          = used.view.mapValues(_.value).toMap
          val (hs, hookRecs) = hooks(ran = true)
          val backfills      = used.values.toVector.sortBy(_.id)
          val (before, after) =
            if pending.isEmpty then
              (backend.releases(plan.ops, plan.ops, previous) ++ backend.render(plan.ops, previous, target, fills), Vector.empty)
            else phased(plan.ops, previous, target, fills, hookFills, hookConverts)
          Decision(
            MigrationPlan(MigrationStatus.Migrated, next, fp, plan.ops, before, blockers, backfills.map(b => s"backfill ${b.id}") ++ hs,
              after),
            previous, lastFp, fills, pending,
            backfills.map(b => encodeStep(Step("backfill", b.id, b.checksum, ran = true))) ++ hookRecs)

object DdlManager:
  /** The history table, in the database's schema beside the mapping's tables. */
  val History = "orm_schema_history"

  /** The name a converted column's old values have during its migration ([[Hook.converts]]). */
  def oldColumn(column: String): String = column + "#old"

  val historyDdl: String =
    s"create table if not exists $History (revision integer primary key, previous_fingerprint text, " +
      "fingerprint text not null, model text not null, statements text not null, steps text not null, applied_at text not null)"
