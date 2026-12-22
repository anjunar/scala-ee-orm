package com.anjunar.scalaee.orm.sqlite.jdbc

import java.sql.{Connection, DriverManager, ResultSet, SQLException, Types}
import java.util.Properties

import scala.collection.mutable

import org.sqlite.{JDBC, SQLiteException}

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.spi.{ConnectionSource, DbConnection, SqlFailure}

/** The connection source over `org.xerial:sqlite-jdbc` (14.4, `scala-ee-orm-sqlite-jdbc`): a small pool of connections
  * to one database file, each opened with foreign keys on, WAL, a busy timeout, `case_sensitive_like` (the query
  * language's `like`, 7.2) and transactions that begin `IMMEDIATE`: a transaction holds SQLite's one write lock from its
  * start, which is what a locking load needs (4.5) and what keeps two writers from a deadlock on upgrading.
  *
  * The statements' parameters are `?n`; every parameter up to the statement's highest is bound, the rest are left out
  * (a step of a save names some of the save's parameters, 14.4). A failure's `sqlState` is SQLite's extended result
  * code by name (`SQLITE_CONSTRAINT_FOREIGNKEY`).
  *
  * A `jdbc:sqlite:` URL goes to the driver this module is built on, without `DriverManager`: that one looks for drivers
  * once per JVM and offers none to a second class loader's first connection (two modules' suites in one sbt JVM, two
  * applications in one server). A URL of another kind, such as a wrapping driver's, is `DriverManager`'s.
  */
final class SqliteJdbcSource(url: String, properties: Properties = new Properties, maxIdle: Int = 4) extends ConnectionSource:
  private val idle = mutable.ArrayDeque.empty[Connection]

  def lease(): DbConnection =
    val c = synchronized(if idle.isEmpty then null else idle.removeHead())
    new Leased(if c == null then open() else c)

  private def open(): Connection =
    val p = new Properties
    p.putAll(properties)
    p.putIfAbsent("foreign_keys", "true")
    p.putIfAbsent("journal_mode", "WAL")
    p.putIfAbsent("busy_timeout", "5000")
    p.putIfAbsent("transaction_mode", "IMMEDIATE")
    try
      val c = if JDBC.isValidURL(url) then JDBC.createConnection(url, p) else DriverManager.getConnection(url, p)
      c.setAutoCommit(true)
      val st = c.createStatement()
      try st.execute("pragma case_sensitive_like = on")
      finally st.close()
      c
    catch case e: SQLException => throw SqliteJdbcSource.failure(e)

  override def close(): Unit = synchronized:
    idle.foreach(c => try c.close() catch case _: SQLException => ())
    idle.clear()

  private final class Leased(c: Connection) extends DbConnection:
    private var released = false

    def query(sql: String, parameters: Seq[String]): Vector[String | Null] =
      val asJson = sql.startsWith(Sqlite.RowsAsJson)
      try
        val st = c.prepareStatement(sql)
        try
          val n = st.getParameterMetaData.getParameterCount
          var i = 0
          while i < n do
            if i < parameters.size && parameters(i) != null then st.setString(i + 1, parameters(i))
            else st.setNull(i + 1, Types.VARCHAR)
            i += 1
          if !st.execute() then Vector.empty
          else
            val rs = st.getResultSet
            if rs == null then Vector.empty
            else
              try
                val out = Vector.newBuilder[String | Null]
                if asJson then while rs.next() do out += SqliteJdbcSource.rowAsJson(rs)
                else while rs.next() do out += rs.getString(1)
                out.result()
              finally rs.close()
        finally st.close()
      catch case e: SQLException => throw SqliteJdbcSource.failure(e)

    // A read-only transaction is `BEGIN DEFERRED` sent by hand, outside the driver's own (immediate) transaction mode
    // (1.1, docs/uow/design.md 7): no write lock, a snapshot in WAL mode.
    private var manual = false
    private def exec(sql: String): Unit =
      try { val st = c.createStatement(); try st.execute(sql) finally st.close() }
      catch case e: SQLException => throw SqliteJdbcSource.failure(e)

    def begin(): Unit =
      try c.setAutoCommit(false)
      catch case e: SQLException => throw SqliteJdbcSource.failure(e)
    override def beginReadOnly(): Unit =
      exec("begin deferred")
      manual = true
    def commit(): Unit =
      if manual then { manual = false; exec("commit") }
      else
        try
          c.commit()
          c.setAutoCommit(true)
        catch case e: SQLException => throw SqliteJdbcSource.failure(e)
    def rollback(): Unit =
      if manual then { manual = false; exec("rollback") }
      else
        try
          c.rollback()
          c.setAutoCommit(true)
        catch case e: SQLException => throw SqliteJdbcSource.failure(e)

    def release(broken: Boolean): Unit =
      if released then throw new IllegalStateException("released twice")
      released = true
      if broken || c.isClosed then (try c.close() catch case _: SQLException => ())
      else
        val keep = SqliteJdbcSource.this.synchronized:
          if idle.size < maxIdle then
            idle.append(c)
            true
          else false
        if !keep then c.close()

object SqliteJdbcSource:
  /** A source for the database file `path` (created if missing). */
  def file(path: java.nio.file.Path): SqliteJdbcSource = new SqliteJdbcSource("jdbc:sqlite:" + path.toAbsolutePath.toString)

  private[jdbc] def failure(e: SQLException): SqlFailure =
    val code = e match
      case s: SQLiteException => s.getResultCode.name
      case _                  => Option(e.getSQLState).getOrElse("?????")
    new SqlFailure(code, None, e.getMessage, e)

  /** A row as one JSON object of its columns by name (`Session.rows`). */
  private[jdbc] def rowAsJson(rs: ResultSet): String =
    val md = rs.getMetaData
    val fields = (1 to md.getColumnCount).map { i =>
      val v = rs.getObject(i) match
        case null                    => Json.Null
        case n: java.lang.Integer    => Json.Num(n.longValue)
        case n: java.lang.Long       => Json.Num(n.longValue)
        case d: java.lang.Double     => Json.Num(d.doubleValue)
        case b: Array[Byte]          => Json.Str(java.util.Base64.getEncoder.encodeToString(b))
        case other                   => Json.Str(other.toString)
      md.getColumnLabel(i) -> v
    }
    new Json.Obj(fields.toVector).render
