package com.anjunar.scalaee.orm

import java.util.UUID

import scala.collection.mutable
import scala.concurrent.duration.*
import scala.util.{Success, Try}

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.core.{Background, Reads, Seen}

/** What committed work changed, as finely as live queries tell changes apart (docs/ARCHITECTURE.md 8.5): of each root's
  * table the ids of the aggregates that changed, `None` where any may have (a bulk update, a statement of the
  * application's own). A change of an owned entity is one of its root.
  *
  * `Database.onChange` answers what this process commits, `Database.changed` takes what another one did: `render` and
  * `parse` carry a change between the servers of one application, whatever takes messages from one to the other.
  * PostgreSQL does it itself (`ChangeRelay`).
  */
final class DataChange private (
    val tables: Map[String, Option[Set[UUID]]],
    /** The tenant of the session that changed it (8.1). */
    val tenant: Option[String],
    /** The space of the session that changed it (2.1, 8.1.1); it says something of the tables that have a space only. */
    val space: Option[UUID],
    /** Whether anything may have changed, whatever `tables` says. */
    val isEverything: Boolean):

  def isEmpty: Boolean = !isEverything && tables.isEmpty

  /** Both in one, of the same tenant; of its space where both are of the same. */
  private[orm] def and(other: DataChange): DataChange =
    if isEverything || other.isEverything then DataChange.everything
    else
      DataChange(other.tables.foldLeft(tables) { case (all, (table, ids)) =>
        all.updated(table, all.get(table) match
          case None       => ids
          case Some(here) => for a <- here; b <- ids if a.size + b.size <= DataChange.MostIds yield a ++ b)
      }, tenant, if space == other.space then space else None)

  /** The same without ids: any aggregate of the tables may have changed. */
  private[orm] def coarse: DataChange =
    if isEverything then this else DataChange(tables.map((table, _) => table -> None), tenant, space)

  /** As JSON, for another process. */
  def render: String =
    if isEverything then """{"everything":true}"""
    else
      val rows = tables.toVector.sortBy(_._1).map((table, ids) =>
        table -> ids.fold[Json](Json.Null)(xs => Json.Arr(xs.toVector.map(id => Json.Str(id.toString)))))
      val whose = tenant.map(t => "tenant" -> Json.Str(t)).toVector ++ space.map(s => "space" -> Json.Str(s.toString))
      new Json.Obj((whose: Vector[(String, Json)]) :+ ("rows" -> new Json.Obj(rows))).render

  override def equals(other: Any): Boolean = other match
    case o: DataChange => tables == o.tables && tenant == o.tenant && space == o.space && isEverything == o.isEverything
    case _             => false
  override def hashCode: Int    = (tables, tenant, space, isEverything).hashCode
  override def toString: String = s"DataChange($render)"

object DataChange:
  /** More ids than that of one table are told as the whole table. */
  private[orm] final val MostIds = 1000

  /** Anything may have changed: what a process says that has missed messages. */
  val everything: DataChange = new DataChange(Map.empty, None, None, true)

  /** `tables`: the tables of roots, each with the ids of the aggregates that changed, or `None` for any of them. */
  def apply(tables: Map[String, Option[Set[UUID]]], tenant: Option[String] = None): DataChange =
    new DataChange(tables, tenant, None, false)

  /** The same of one space of the tenant (2.1, 8.1.1). */
  def apply(tables: Map[String, Option[Set[UUID]]], tenant: Option[String], space: Option[UUID]): DataChange =
    new DataChange(tables, tenant, space, false)

  /** What `render` wrote. An `IllegalArgumentException` where the text is something else. */
  def parse(text: String): DataChange =
    def bad: Nothing = throw new IllegalArgumentException(s"not a DataChange: $text")
    val fields = Try(Json.parse(text)) match
      case Success(o: Json.Obj) => o.fields.toMap
      case _                    => bad
    if fields.get("everything").contains(Json.True) then everything
    else
      val tenant = fields.get("tenant").map { case Json.Str(t) => t; case _ => bad }
      val space  = fields.get("space").map { case Json.Str(s) => Try(UUID.fromString(s)).getOrElse(bad); case _ => bad }
      fields.get("rows") match
        case Some(rows: Json.Obj) =>
          DataChange(rows.fields.map {
            case (table, Json.Null)    => table -> None
            case (table, Json.Arr(xs)) => table -> Some(xs.iterator.map { case Json.Str(id) => Try(UUID.fromString(id)).getOrElse(bad); case _ => bad }.toSet)
            case _                     => bad
          }.toMap, tenant, space)
        case _ => bad

/** How a database's live queries run (docs/ARCHITECTURE.md 8.5).
  *
  * @param atOnce how many run at the same time, each with a connection of the source: the others wait for their turn, and
  *               what changes meanwhile is one run for them
  * @param pause  how long a live query rests after a run: what changes meanwhile is one run too
  * @param report hears of a run that failed; the query runs again after a second, then after two, up to half a minute, or
  *               with the next change that concerns it
  */
final case class LiveSettings(
    atOnce: Int = 4,
    pause: FiniteDuration = 50.millis,
    report: Throwable => Unit = LiveSettings.print):
  require(atOnce > 0, s"atOnce is $atOnce: at least one live query runs at a time")

object LiveSettings:
  /** Prints the failure to the standard error stream. */
  val print: Throwable => Unit = t =>
    System.err.println("[scala-ee-orm] a live query failed; it runs again soon:")
    t.printStackTrace()

/** A query that runs again when the data it read has changed (docs/ARCHITECTURE.md 8.5), from `Database.live` until
  * [[close]]:
  *
  * {{{
  * val open = db.live:
  *   val tasks = Session.current.query[Task].where(_.done === false).list
  *   println(s"${tasks.size} to do")
  * }}}
  *
  * The body runs soon after `live` returned, never on its caller's thread, in a read-only session of its own. While it
  * runs, the session notes what it reads, lazy loads included: an aggregate read by its id (`get`, `find`, a reference,
  * a collection) counts by itself, every other statement by its tables. When a transaction or a statement of any session
  * of this database is committed that changed something of it, the body runs again, one run at a time; what comes in the
  * middle of a run is one more run after it.
  *
  * So the body only describes how things are now. It may run though nothing it shows has changed, and it does not see the
  * states in between. What it reads in another way is not noted: another session, a database that something else than
  * this ORM writes (`Database.changed` tells of that), a table that belongs to no described root.
  */
final class LiveQuery private[orm] (db: Database, scope: SessionScope, body: Session ?=> Unit) extends AutoCloseable:
  import LiveQuery.Phase

  // All guarded by `this`.
  private var phase                = Phase.Due
  private var seen: Seen | Null    = null             // what the last run read
  private val missed               = mutable.ArrayBuffer.empty[DataChange] // what was committed while it ran
  private var again                = false            // asked for while it ran
  private var restsUntil           = Long.MinValue
  private var failures             = 0
  private var alarm                = 0                // the latest try after a failure; an earlier one does nothing
  private var completed            = 0L

  /** How many runs have come to their end. */
  def runs: Long = synchronized(completed)

  /** Runs the body again, though nothing is known to have changed. */
  def refresh(): Unit =
    val now = synchronized {
      if phase == Phase.Running then again = true
      due()
    }
    if now then start()

  /** No run begins any more. One that is on its way goes on to its end. */
  def close(): Unit =
    synchronized { phase = Phase.Closed }
    db.liveQueries.remove(this)

  def isClosed: Boolean = synchronized(phase == Phase.Closed)

  private[orm] def heard(change: DataChange): Unit =
    val now = synchronized {
      if phase == Phase.Running then
        if missed.size < LiveQuery.MostMissed then missed += change else again = true
        false
      else phase == Phase.Idle && concerns(change) && due()
    }
    if now then start()

  private def concerns(change: DataChange): Boolean = seen != null && seen.nn.touchedBy(change)

  /** Whether the caller has to start it. */
  private def due(): Boolean =
    if phase != Phase.Idle then false
    else
      phase = Phase.Due
      true

  private[orm] def start(): Unit =
    val rest = synchronized(if completed == 0 && failures == 0 then 0L else restsUntil - System.nanoTime())
    if rest <= 0 then db.liveQueries.ready(this)
    else Background.after(rest.nanos)(() => db.liveQueries.ready(this))

  private[orm] def run(): Unit =
    val go = synchronized {
      val is = phase == Phase.Due
      if is then
        phase = Phase.Running
        missed.clear()
        again = false
      is
    }
    if go then
      val reads = new Reads
      var failure: Throwable | Null = null
      var read: Seen | Null         = null
      try
        val session = db.openSession(readOnly = true, scope)
        session.reads = reads
        try body(using session)
        finally session.close()
      catch case t: Throwable => failure = t
      try read = reads.settled(scope.tenant, scope.space, db.liveQueries.topology)
      catch case t: Throwable => if failure == null then failure = t
      ended(read, failure)

  private def ended(read: Seen | Null, failure: Throwable | Null): Unit =
    var told = false // whether the failure is worth a report: a row that was deleted under the body's hands is not
    var next = false
    synchronized {
      if phase != Phase.Closed then
        phase = Phase.Idle
        seen = read
        restsUntil = System.nanoTime() + db.liveSettings.pause.toNanos
        val stale = again || missed.exists(concerns)
        missed.clear()
        if failure == null then
          failures = 0
          completed += 1
        else
          failures += 1
          told = !stale || failures > 1
          if !stale then
            alarm += 1
            val mine = alarm
            Background.after(math.min(30L, 1L << math.min(failures - 1, 5)).seconds)(() => rang(mine))
        next = stale && due()
    }
    if told then
      try db.liveSettings.report(failure.nn)
      catch case t: Throwable => LiveSettings.print(t)
    if next then start()

  private def rang(which: Int): Unit =
    val now = synchronized(which == alarm && failures > 0 && due())
    if now then start()

private object LiveQuery:
  final val MostMissed = 100

  enum Phase:
    /** It waits for a change. */
    case Idle
    /** It rests, or waits for its turn. */
    case Due
    case Running
    case Closed
