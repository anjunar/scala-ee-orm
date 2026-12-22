package com.anjunar.scalaee.orm.jdbc

import java.sql.{Connection, Driver, DriverManager, SQLException, Types}
import java.util.Properties
import javax.sql.DataSource

import scala.collection.mutable

import org.postgresql.{PGConnection, PGStatement}

import com.anjunar.scalaee.orm.spi.{ConnectionSource, DbConnection, NotificationListener, Notifications, PostgresVersion, SqlFailure}

/** The connection source over pgJDBC (10.2, `scala-ee-orm-jdbc`): connections that use the generic plan of every
  * statement from its first execution (`plan_cache_mode`, 5.5 point 3, E-O19). Statements are prepared on the server
  * from their first execution (`prepareThreshold` 1) and cached by the driver; parameters are bound as untyped text
  * (`Types.OTHER`) and cast in the statement.
  *
  * Three kinds (1.1, WP17, A-O10):
  *  - `new JdbcSource(url, properties)`: the driver's connections from a URL, kept idle here (up to `maxIdle`); an
  *    `options` property of the caller's replaces the plan setting.
  *    The driver is found by `DriverManager`, else, where `DriverManager` offers none to this class (pgJDBC registered
  *    from another class loader, as when two modules' suites share one sbt JVM), through `ServiceLoader[Driver]` over
  *    the ORM's class loader and the thread's context class loader (1.1, the stack's driver finding).
  *  - [[JdbcSource.byDriver]]`(driver, url, properties)`: the same over a given driver's `connect`, without
  *    `DriverManager` (1.1, the stack's driver finding).
  *  - [[JdbcSource.over]]`(dataSource)`: connections from a `javax.sql.DataSource` that opens a new one each time
  *    (`PGSimpleDataSource`), kept idle here the same way. It needs no `DriverManager` either:
  *    `JdbcSource.over(new PGSimpleDataSource { setURL(url) })`.
  *  - [[JdbcSource.pool]]`(dataSource)`: a pool (Agroal, HikariCP) does the pooling. A lease borrows a connection, its
  *    release closes it (back to the pool), and a broken one is aborted (`Connection.abort`), so that the pool
  *    discards it. The plan setting is sent once per physical connection the pool hands out.
  *
  * A data source must hand out pgJDBC's connections, or wrappers that unwrap to `PGConnection`. With `genericPlans`
  * false no setting is sent, for a data source whose `options` set it already. A server older than PostgreSQL 15 is
  * refused when its first connection is leased (`PostgresVersion`).
  */
final class JdbcSource private (connect: () => Connection, maxIdle: Int, pooled: Boolean, genericPlans: Boolean)
    extends ConnectionSource, Notifications:
  private val idle = mutable.ArrayDeque.empty[Connection]
  // the physical connections of a pool that are checked and have the plan setting already
  private val configured = java.util.Collections.synchronizedMap(new java.util.WeakHashMap[AnyRef, java.lang.Boolean])

  /** Connections from pgJDBC's `url` with `properties`, up to `maxIdle` of them kept idle. */
  def this(url: String, properties: Properties = new Properties, maxIdle: Int = 8) =
    this(() => JdbcSource.byUrl(url, properties), maxIdle, false, false)

  def lease(): DbConnection =
    if pooled then
      val c = try connect() catch case e: SQLException => throw failure(e)
      try
        if !c.getAutoCommit then c.setAutoCommit(true)
        val physical: AnyRef = if c.isWrapperFor(classOf[PGConnection]) then c.unwrap(classOf[PGConnection]) else c
        if !configured.containsKey(physical) then
          PostgresVersion.check(JdbcSource.serverVersion(c))
          if genericPlans then JdbcSource.generic(c)
          configured.put(physical, java.lang.Boolean.TRUE)
      catch
        case e: SQLException =>
          JdbcSource.discard(c)
          throw failure(e)
        case e: SqlFailure =>
          JdbcSource.discard(c)
          throw e
      new Leased(c)
    else
      val c = synchronized(if idle.isEmpty then null else idle.removeHead())
      new Leased(if c != null then c else try open() catch case e: SQLException => throw failure(e))

  private def open(): Connection =
    val c = connect()
    try
      PostgresVersion.check(JdbcSource.serverVersion(c))
      if genericPlans then JdbcSource.generic(c)
      c.setAutoCommit(true)
      c
    catch
      case e: (SQLException | SqlFailure) =>
        JdbcSource.discard(c)
        throw e

  /** Listens on a virtual thread, with a connection that `close` does not touch: one more than `maxIdle`, or one of the
    * pool's for as long as it listens.
    */
  def listen(channel: String, listener: NotificationListener): AutoCloseable =
    val listening = new Listening(channel, listener)
    Thread.ofVirtual().name("scala-ee-orm-listen").inheritInheritableThreadLocals(false).start(listening)
    listening

  private final class Listening(channel: String, listener: NotificationListener) extends Runnable, AutoCloseable:
    private var closed                       = false
    private var connection: Connection | Null = null

    def close(): Unit =
      val c = synchronized { closed = true; notifyAll(); connection }
      if c != null then JdbcSource.discard(c.nn) // its socket: the thread waits at it

    private def isClosed: Boolean = synchronized(closed)

    def run(): Unit =
      var failures = 0
      while !isClosed do
        try
          val c = connect()
          synchronized { connection = c }
          try
            c.setAutoCommit(true)
            val st = c.createStatement()
            try st.execute("listen \"" + channel.replace("\"", "\"\"") + "\"")
            finally st.close()
            failures = 0
            if !isClosed then listener.began()
            val pg = c.unwrap(classOf[PGConnection])
            while !isClosed do
              val told = pg.getNotifications(JdbcSource.ListenMillis)
              // a connection cut without a word looks like silence
              if told == null || told.isEmpty then
                if !c.isValid(5) then throw new SQLException("the connection that listens does not answer any more", "08006")
              else told.foreach(n => if !isClosed then listener.heard(n.getParameter))
          finally
            synchronized { connection = null }
            JdbcSource.discard(c)
        catch
          case t: Throwable =>
            if !isClosed then
              failures += 1
              listener.lost(t match
                case e: SQLException => failure(e)
                case other           => other)
              val until = System.nanoTime() + (1000000000L << math.min(failures - 1, 5)).min(30000000000L)
              synchronized:
                while !closed && System.nanoTime() < until do wait(math.max(1L, (until - System.nanoTime()) / 1000000))

  override def close(): Unit = synchronized:
    idle.foreach(c => try c.close() catch case _: SQLException => ())
    idle.clear()

  private def failure(e: SQLException, lost: Boolean = false): SqlFailure =
    val constraint = e match
      case p: org.postgresql.util.PSQLException => Option(p.getServerErrorMessage).flatMap(m => Option(m.getConstraint))
      case _                                    => None
    new SqlFailure(Option(e.getSQLState).getOrElse("?????"), constraint, e.getMessage, e, lost)

  private final class Leased(c: Connection) extends DbConnection:
    private var released = false
    // the connection broke or the server ended it (08xxx, 57P0x): never back to the idle list or the pool
    private var lost = false

    private def failed(e: SQLException, commit: Boolean = false): SqlFailure =
      val state = Option(e.getSQLState).getOrElse("")
      if state.startsWith("08") || state.startsWith("57P0") then lost = true
      failure(e, lost = commit && state.startsWith("08"))

    def query(sql: String, parameters: Seq[String]): Vector[String | Null] =
      val (text, order) = JdbcSource.translate(sql)
      try
        val st = c.prepareStatement(text)
        try
          if pooled && st.isWrapperFor(classOf[PGStatement]) then st.unwrap(classOf[PGStatement]).setPrepareThreshold(1)
          for (n, i) <- order.zipWithIndex do st.setObject(i + 1, parameters(n - 1), Types.OTHER)
          if !st.execute() then Vector.empty // DDL and other statements without rows
          else
            val rs = st.getResultSet
            try
              val out = Vector.newBuilder[String | Null]
              while rs.next() do out += rs.getString(1)
              out.result()
            finally rs.close()
        finally st.close()
      catch case e: SQLException => throw failed(e)

    def begin(): Unit =
      try c.setAutoCommit(false)
      catch case e: SQLException => throw failed(e)
    def commit(): Unit =
      try
        c.commit()
        c.setAutoCommit(true)
      catch
        case e: SQLException =>
          // 08xxx: the connection broke; whether COMMIT reached the server is unknown (4.5).
          throw failed(e, commit = true)
    def rollback(): Unit =
      try
        c.rollback()
        c.setAutoCommit(true)
      catch case e: SQLException => throw failed(e)

    override def serverVersion: Int =
      try JdbcSource.serverVersion(c)
      catch case e: SQLException => throw failed(e)

    def release(broken: Boolean): Unit =
      if released then throw new IllegalStateException("released twice")
      released = true
      if pooled then
        if broken || lost then JdbcSource.discard(c)
        else (try c.close() catch case _: SQLException => ())
      else if broken || lost || c.isClosed then (try c.close() catch case _: SQLException => ())
      else
        val keep = JdbcSource.this.synchronized:
          if idle.size < maxIdle then
            idle.append(c)
            true
          else false
        if !keep then c.close()

object JdbcSource:
  /** How long a connection that listens may be silent before it is asked whether it is still there. */
  private final val ListenMillis = 20000

  private val cache = new java.util.concurrent.ConcurrentHashMap[String, (String, Vector[Int])]

  /** Connections from `dataSource`, which opens a new one each time (`PGSimpleDataSource`); up to `maxIdle` kept idle
    * here. Each gets the plan setting when it is opened, unless `genericPlans` is false (1.1, WP17).
    */
  def over(dataSource: DataSource, maxIdle: Int = 8, genericPlans: Boolean = true): JdbcSource =
    new JdbcSource(() => dataSource.getConnection, maxIdle, false, genericPlans)

  /** Connections borrowed from the pool `dataSource` (Agroal, HikariCP) for each lease and given back on release; a
    * broken one is aborted. Each physical connection gets the plan setting once, unless `genericPlans` is false (1.1,
    * WP17, A-O10).
    */
  def pool(dataSource: DataSource, genericPlans: Boolean = true): JdbcSource =
    new JdbcSource(() => dataSource.getConnection, 0, true, genericPlans)

  /** Connections from `driver.connect(url, properties)`, without `DriverManager`, up to `maxIdle` kept idle; the
    * properties and the plan setting as for a URL (1.1, the stack's driver finding).
    */
  def byDriver(driver: Driver, url: String, properties: Properties = new Properties, maxIdle: Int = 8): JdbcSource =
    new JdbcSource(() => connectWith(driver, url, settings(properties)), maxIdle, false, false)

  private def connectWith(driver: Driver, url: String, p: Properties): Connection =
    val c = driver.connect(url, p)
    if c == null then throw new SQLException(s"${driver.getClass.getName} does not accept $url", "08001") else c

  // the driver ServiceLoader found for a URL DriverManager offers none for
  private val found = new java.util.concurrent.ConcurrentHashMap[String, Driver]

  /** A driver that accepts `url`, by `ServiceLoader[Driver]` over the ORM's class loader, then the thread's context
    * class loader .
    */
  private def serviced(url: String): Option[Driver] =
    val known = found.get(url)
    if known != null then Some(known)
    else
      val loaders = Vector(classOf[JdbcSource].getClassLoader, Thread.currentThread.getContextClassLoader).filter(_ != null).distinct
      var hit: Driver | Null = null
      for cl <- loaders if hit == null do
        val it = java.util.ServiceLoader.load(classOf[Driver], cl).iterator
        var more = true
        while hit == null && more do
          try
            more = it.hasNext
            if more then
              val d = it.next()
              if (try d.acceptsURL(url) catch case _: SQLException => false) then hit = d
          catch case _: java.util.ServiceConfigurationError => () // a provider that cannot be loaded here
      if hit == null then None
      else
        found.put(url, hit)
        Some(hit)
  private def settings(properties: Properties): Properties =
    val p = new Properties
    p.putAll(properties)
    p.putIfAbsent("stringtype", "unspecified")
    p.putIfAbsent("prepareThreshold", "1")
    // The generic plan from the first execution (5.5 point 3, E-O19): the save of a deep aggregate costs about 2.2 ms
    // while PostgreSQL plans its first five executions on a connection one by one, 0.8 ms with the generic plan.
    p.putIfAbsent("options", "-c plan_cache_mode=force_generic_plan")
    p

  private def byUrl(url: String, properties: Properties): Connection =
    val p = settings(properties)
    val offered = try DriverManager.getDriver(url) != null catch case _: SQLException => false
    if offered then DriverManager.getConnection(url, p)
    else serviced(url) match
      case Some(d) => connectWith(d, url, p)
      case None    => DriverManager.getConnection(url, p) // its "No suitable driver"

  /** The server's major version, which pgJDBC has from the connection's start, without a statement. */
  private def serverVersion(c: Connection): Int = c.getMetaData.getDatabaseMajorVersion

  /** The generic plan from the first execution (E-O19) on a connection a data source opened. */
  private def generic(c: Connection): Unit =
    val st = c.createStatement()
    try st.execute("set plan_cache_mode = force_generic_plan")
    finally st.close()

  /** A connection that must not be used again: aborted, so that a pool discards it; closed if that fails. */
  private def discard(c: Connection): Unit =
    try c.abort((r: Runnable) => r.run())
    catch case _: Throwable => (try c.close() catch case _: SQLException => ())

  /** The core writes PostgreSQL's `$n` parameters (the same text goes to node-postgres); pgJDBC wants `?`. Each `$n`
    * becomes `?` bound to parameter n (a parameter used twice is bound twice), and the `?` operator of `jsonb` becomes
    * pgJDBC's escape `??`. String literals and quoted identifiers are left alone.
    */
  def translate(sql: String): (String, Vector[Int]) =
    cache.computeIfAbsent(sql, s => {
      val out   = new java.lang.StringBuilder
      val order = Vector.newBuilder[Int]
      var i     = 0
      while i < s.length do
        val ch = s.charAt(i)
        if ch == '\'' || ch == '"' then
          val end = s.indexOf(ch, i + 1)
          val stop = if end < 0 then s.length else end + 1
          out.append(s, i, stop)
          i = stop
        else if ch == '$' && i + 1 < s.length && s.charAt(i + 1).isDigit then
          var j = i + 1
          while j < s.length && s.charAt(j).isDigit do j += 1
          order += s.substring(i + 1, j).toInt
          out.append('?')
          i = j
        else if ch == '?' then
          out.append("??")
          i += 1
        else
          out.append(ch)
          i += 1
      (out.toString, order.result())
    })
