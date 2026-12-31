package com.anjunar.scalaee.orm.core

import java.util.UUID

import scala.collection.mutable
import scala.concurrent.duration.Duration
import scala.util.Try

import com.anjunar.scalaee.orm.{DataChange, Database, LiveQuery}
import com.anjunar.scalaee.orm.spi.Waits
import com.anjunar.scalaee.reflection.{ClassKind, Reflection}

/** What a live query's run read (docs/ARCHITECTURE.md 8.5): statements by their text, aggregates by their ids. */
private[orm] final class Reads:
  private val statements = mutable.HashSet.empty[String]
  private val rows       = mutable.HashMap.empty[String, mutable.HashSet[UUID]]

  def statement(sql: String): Unit                    = statements += sql
  def aggregates(table: String, ids: Iterable[UUID]): Unit = rows.getOrElseUpdate(table, mutable.HashSet.empty) ++= ids

  def settled(tenant: Option[String], space: Option[UUID], topology: Topology): Seen =
    new Seen(statements.iterator.flatMap(topology.named).toSet, rows, tenant, space, topology)

/** What a run read, once it is over: compared with every commit, so by the roots' tables. */
private[orm] final class Seen(tables: Set[String], rows: collection.Map[String, collection.Set[UUID]], tenant: Option[String],
                              space: Option[UUID], topology: Topology):
  def touchedBy(change: DataChange): Boolean =
    change.isEverything || change.tables.exists { (table, ids) =>
      (tables.contains(table) || rows.get(table).exists(read => ids.forall(_.exists(read.contains)))) &&
        // another tenant's rows of a table that has a tenant were never read
        !(tenant.isDefined && change.tenant.isDefined && tenant != change.tenant && topology.tenantScoped(table)) &&
        // nor another space's of one that has a space (8.1.1)
        !(space.isDefined && change.space.isDefined && space != change.space && topology.spaceScoped(table))
    }

/** What a session wrote, until its commit tells the live queries of it (docs/ARCHITECTURE.md 8.5). */
private[orm] final class Writes(tenant: Option[String], space: Option[UUID]):
  private val rows    = mutable.HashMap.empty[String, mutable.HashSet[UUID] | Null] // null: any row of the table
  private val deletes = mutable.HashSet.empty[String]                               // tables that lost rows
  private val texts   = mutable.HashSet.empty[String]                               // statements known by their text only
  private var spaces  = false                                                       // another space than the session's lost its rows

  def aggregate(table: String, id: UUID): Unit = rows.getOrElseUpdate(table, mutable.HashSet.empty) match
    case null => ()
    case ids  =>
      ids += id
      if ids.size > DataChange.MostIds then rows(table) = null
  def table(name: String): Unit    = rows(name) = null
  def deleted(from: String): Unit  = deletes += from
  def statement(sql: String): Unit = texts += sql
  def anySpace(): Unit             = spaces = true

  def change(topology: Topology): DataChange =
    val whole      = mutable.HashSet.empty[String]
    var everyTenant = false
    var everySpace  = spaces
    // rows that go with a root of no tenant or no space were anybody's: the change is not of this session's then
    def cascade(from: String): Unit =
      val lost = topology.cascades(from)
      whole ++= lost
      everyTenant ||= !topology.tenantScoped(from) && lost.exists(topology.tenantScoped)
      everySpace ||= !topology.spaceScoped(from) && lost.exists(topology.spaceScoped)
    for sql <- texts do
      val named = topology.named(sql)
      whole ++= named
      if Topology.Deletes.findFirstIn(sql).isDefined then named.foreach(cascade)
    deletes.foreach(cascade)
    for t <- rows.keys ++ whole.toVector do whole ++= topology.alsoRead(t)
    DataChange(rows.iterator.map((t, ids) => t -> Option(ids).map(_.toSet)).toMap ++ whole.map(_ -> None),
      if everyTenant then None else tenant, if everyTenant || everySpace then None else space)

/** Which root's table stands for a table: what a live query compares (docs/ARCHITECTURE.md 8.5). From the described,
  * concrete roots.
  */
private[orm] final class Topology(db: Database):
  private val roots: Vector[EntityMapping] = Reflection.registry.classes.iterator
    .filter(c => c.kind == ClassKind.Class && !c.modifiers.isAbstract && db.mapping.isRoot(c))
    .flatMap(c => Try(db.mappingOf(c).base).toOption)
    .toVector.distinctBy(_.descriptor.id.value)

  // by a table's name in lower case, the tables of the roots whose aggregates have it: one, unless two classes share it
  private val owners: Map[String, Set[String]] =
    roots.flatMap(r => Try(db.aggregateTables(r)).getOrElse(Vector.empty).map(_ -> r.table)).groupMap(_._1.toLowerCase)(_._2).view.mapValues(_.toSet).toMap

  private val shared: Map[String, Set[String]] =
    roots.map(r => r.table -> Try(db.aggregateTables(r)).getOrElse(Vector.empty).flatMap(t => owners(t.toLowerCase)).toSet).groupMapReduce(_._1)(_._2)(_ ++ _)
      .map((table, all) => table -> (all - table))

  /** The roots' tables that share a table with `root`'s aggregate, itself apart. */
  def alsoRead(root: String): Set[String] = shared.getOrElse(root, Set.empty)

  private val cascading: Map[String, Set[String]] =
    val direct = roots.flatMap { r =>
      for
        e           <- r +: r.tree.map(_.element)
        c           <- (e +: e.variants).flatMap(_.columns)
        (sym, goes) <- c.references.toVector if goes
        target      <- Try(db.mapping.of(sym).rootMapping.table).toOption
      yield target -> r.table
    }.groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap
    def from(t: String, known: Set[String]): Set[String] =
      direct.getOrElse(t, Set.empty).diff(known).foldLeft(known)((k, next) => from(next, k + next))
    direct.keysIterator.map(t => t -> from(t, Set.empty)).toMap

  /** The roots' tables that lose rows with one of `root`'s aggregate (`@References(…, OnDelete.Cascade)`). */
  def cascades(root: String): Set[String] = cascading.getOrElse(root, Set.empty)

  private val scoped = roots.filter(_.tenantScoped).map(_.table).toSet
  def tenantScoped(root: String): Boolean = scoped(root)

  private val spaced = roots.filter(_.spaceScoped).map(_.table).toSet
  def spaceScoped(root: String): Boolean = spaced(root)

  private val texts = mutable.HashMap.empty[String, Set[String]]

  /** The roots' tables a statement names, found once per text. A name that only looks like a table's counts too: the
    * query runs once too often then, never once too few.
    */
  def named(sql: String): Set[String] = texts.synchronized:
    if texts.size > Topology.MostTexts then texts.clear() // an application that puts values into its statements' text
    texts.getOrElseUpdate(sql, Topology.Name.findAllMatchIn(sql).flatMap { m =>
      val name = if m.group(1) != null then m.group(1).replace("\"\"", "\"") else m.group(2)
      owners.getOrElse(name.toLowerCase, Set.empty)
    }.toSet)

private[orm] object Topology:
  final val MostTexts = 10000

  // every letter beyond ASCII, without \p{L}: JavaScript has that from ES2018 on only
  val Name    = """"((?:[^"]|"")+)"|([A-Za-z_\u0080-\uffff][A-Za-z0-9_$\u0080-\uffff]*)""".r
  val Deletes = """(?i)\b(?:delete|truncate|replace|merge)\b""".r

/** A database's live queries and who else hears of its commits (docs/ARCHITECTURE.md 8.5). */
private[orm] final class LiveQueries(db: Database):
  @volatile private var open      = Set.empty[LiveQuery]
  @volatile private var listeners = Vector.empty[DataChange => Unit]
  private val waiting             = mutable.Queue.empty[LiveQuery]
  private var working             = 0
  private var found: Topology | Null = null

  def topology: Topology = db.synchronized:
    if found == null then found = new Topology(db)
    found.nn

  /** Whether anybody would hear of a commit. Asked after it: who comes later reads what it wrote. */
  def listening: Boolean = open.nonEmpty || listeners.nonEmpty

  def add(query: LiveQuery): Unit =
    synchronized { open += query }
    query.start()
  def remove(query: LiveQuery): Unit = synchronized { open -= query }

  def listen(listener: DataChange => Unit): AutoCloseable =
    val mine: DataChange => Unit = change => listener(change)
    synchronized { listeners :+= mine }
    () => synchronized { listeners = listeners.filterNot(_ eq mine) }

  /** A session of this database committed `writes`. */
  def committed(writes: Writes): Unit = if listening then
    val change = writes.change(topology)
    if !change.isEmpty then
      heard(change)
      listeners.foreach { l =>
        try l(change)
        catch case t: Throwable => db.liveSettings.report(t)
      }

  /** Something changed, here or elsewhere. */
  def heard(change: DataChange): Unit = open.foreach(_.heard(change))

  /** `query` runs as soon as fewer than `LiveSettings.atOnce` do. */
  def ready(query: LiveQuery): Unit =
    val free = synchronized {
      waiting += query
      working < db.liveSettings.atOnce && { working += 1; true }
    }
    if free then work()

  private def work(): Unit = Background.after(Duration.Zero)(() => Waits.start { () =>
    val query = synchronized(waiting.removeHeadOption())
    try query.foreach(_.run())
    finally
      val more = synchronized(waiting.nonEmpty || { working -= 1; false })
      if more then work()
  })
