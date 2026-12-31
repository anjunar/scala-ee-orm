package com.anjunar.scalaee.orm

import java.util.UUID

import scala.collection.mutable
import scala.concurrent.duration.*
import scala.util.{Success, Try}

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.core.{Background, Mapping}
import com.anjunar.scalaee.orm.spi.{NotificationListener, Notifications, Waits}

/** Tells the live queries of an application's other servers what this one commits, and its own what the others do
  * (docs/ARCHITECTURE.md 8.5.3), through the PostgreSQL database they share. One on each server, for as long as it runs:
  *
  * {{{
  * val source = new JdbcSource(url)
  * val db     = new Database(source)
  * val relay  = ChangeRelay(db, source)
  * }}}
  *
  * After a commit it sends the tables and ids with `NOTIFY`, never a value; what is committed while it sends goes out
  * together. A transaction is never slower for it, and never fails for it. The other side of that: a server that dies in
  * the moment between its commit and the message leaves the others behind, until something else changes what they read or
  * the server is back, for each says "anything may have changed" when it starts. So does one to itself whose connection
  * was away.
  *
  * It keeps one connection to itself. That has to reach the server itself: PgBouncer's transaction mode forgets a
  * `LISTEN`. Databases without `LISTEN`, or another way between the servers, take `Database.onChange` and
  * `Database.changed`.
  */
final class ChangeRelay private (db: Database, source: Notifications, channel: String) extends AutoCloseable, NotificationListener:
  require(channel.matches("[A-Za-z_][A-Za-z0-9_]{0,62}"), s"the channel '$channel': up to 63 letters, digits and _, no digit first")

  private val me = Uuid7.next().toString

  // Guarded by `this`.
  private val unsent    = mutable.LinkedHashMap.empty[(Option[String], Option[UUID]), DataChange] // by tenant and space
  private var sending   = false
  private var failures  = 0
  private var greeted   = false
  private var listening = false
  private var closed    = false

  private val hears   = db.onChange(tell)
  private val listens = source.listen(channel, this)

  /** Whether it hears the others now. */
  def isListening: Boolean = synchronized(listening && !closed)

  /** Neither sends nor hears any more; what waits to be sent is dropped. */
  def close(): Unit =
    synchronized {
      closed = true
      unsent.clear()
    }
    hears.close()
    listens.close()

  // ---- hearing -----------------------------------------------------------------------------------------------------

  def began(): Unit =
    val first = synchronized {
      val is = !greeted
      greeted = true
      listening = true
      is
    }
    db.changed(DataChange.everything)
    if first then tell(DataChange.everything) // for what this server's last run may have left untold

  def heard(payload: String): Unit = Try(Json.parse(payload)) match
    case Success(o: Json.Obj) if o.fields.contains("from" -> Json.Str(me)) => ()
    case Success(o: Json.Obj) =>
      // what a later version of the application says in another way is still a change
      db.changed(o.fields.collectFirst { case ("change", c) => c }.flatMap(c => Try(DataChange.parse(c.render)).toOption).getOrElse(DataChange.everything))
    case _ => db.changed(DataChange.everything)

  def lost(failure: Throwable): Unit =
    synchronized { listening = false }
    db.liveSettings.report(failure)

  // ---- telling -----------------------------------------------------------------------------------------------------

  private def tell(change: DataChange): Unit =
    val begin = synchronized {
      if closed then false
      else
        add(change)
        !sending && { sending = true; true }
    }
    if begin then send(Duration.Zero)

  private def add(change: DataChange): Unit =
    if unsent.size >= ChangeRelay.MostScopes then // many spaces: those of a tenant in one
      val all = unsent.values.toVector
      unsent.clear()
      all.foreach(c => put((c.tenant, None), c))
    if change.isEverything || unsent.get((None, None)).exists(_.isEverything) || unsent.size >= ChangeRelay.MostScopes then
      unsent.clear()
      unsent((None, None)) = DataChange.everything
    else put((change.tenant, change.space), change)

  private def put(scope: (Option[String], Option[UUID]), change: DataChange): Unit =
    unsent(scope) = unsent.get(scope).fold(change)(_.and(change))

  private def send(delay: FiniteDuration): Unit = Background.after(delay)(() => Waits.start(() => sendNow()))

  private def sendNow(): Unit =
    val changes = synchronized {
      val all = unsent.values.toVector
      unsent.clear()
      all
    }
    val failure: Throwable | Null =
      try
        if changes.nonEmpty then deliver(changes)
        null
      catch case t: Throwable => t
    val next = synchronized {
      if failure == null then failures = 0
      else
        failures += 1
        if !closed then changes.foreach(add)
      if closed || unsent.isEmpty then
        sending = false
        None
      else Some(if failure == null then Duration.Zero else math.min(30L, 1L << math.min(failures - 1, 5)).seconds)
    }
    if failure != null then db.liveSettings.report(failure.nn)
    next.foreach(send)

  private def deliver(changes: Vector[DataChange]): Unit =
    val c      = db.source.lease()
    var broken = true
    try
      for change <- changes do c.query("select pg_notify($1::text, $2::text)::text", Seq(channel, payload(change)))
      broken = false
    finally c.release(broken)

  /** PostgreSQL takes less than 8000 bytes: the ids go first, then the tables. */
  private def payload(change: DataChange): String =
    def text(c: DataChange) = s"""{"from":"$me","change":${c.render}}"""
    Iterator(change, change.coarse).map(text).find(_.getBytes("UTF-8").length < 8000).getOrElse(text(DataChange.everything))

object ChangeRelay:
  private final val MostScopes = 50

  /** Relays on `channel`, which every server of the application names alike, and no other application in the database. */
  def apply(db: Database, source: Notifications, channel: String = "scala_ee_orm"): ChangeRelay = new ChangeRelay(db, source, channel)
