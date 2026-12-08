package com.anjunar.scalaee.orm.jdbc

import java.sql.{Connection, DriverManager, SQLException}
import java.util.Properties

import scala.collection.mutable

import com.anjunar.scalaee.orm.spi.{ConnectionSource, DbConnection, SqlFailure}

/** The connection source over pgJDBC (10.2, `scala-ee-orm-jdbc`): a small pool of long-lived connections that use
  * the generic plan of every statement from its first execution (`plan_cache_mode`, 5.5 point 3, E-O19; an `options`
  * property of the caller's replaces it). Statements are prepared and cached by
  * the driver (`prepareThreshold`); parameters are sent as untyped text and cast in the statement.
  */
final class JdbcSource(url: String, properties: Properties = new Properties, maxIdle: Int = 8) extends ConnectionSource:
  private val idle = mutable.ArrayDeque.empty[Connection]

  def lease(): DbConnection =
    val c = synchronized(if idle.isEmpty then null else idle.removeHead())
    new Leased(if c == null then open() else c)

  private def open(): Connection =
    val p = new Properties
    p.putAll(properties)
    p.putIfAbsent("stringtype", "unspecified")
    p.putIfAbsent("prepareThreshold", "1")
    // The generic plan from the first execution (5.5 point 3, E-O19): the save of a deep aggregate costs about 2.2 ms
    // while PostgreSQL plans its first five executions on a connection one by one, 0.8 ms with the generic plan.
    p.putIfAbsent("options", "-c plan_cache_mode=force_generic_plan")
    val c = DriverManager.getConnection(url, p)
    c.setAutoCommit(true)
    c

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

    def query(sql: String, parameters: Seq[String]): Vector[String | Null] =
      val (text, order) = JdbcSource.translate(sql)
      try
        val st = c.prepareStatement(text)
        try
          for (n, i) <- order.zipWithIndex do st.setString(i + 1, parameters(n - 1))
          if !st.execute() then Vector.empty // DDL and other statements without rows
          else
            val rs = st.getResultSet
            try
              val out = Vector.newBuilder[String | Null]
              while rs.next() do out += rs.getString(1)
              out.result()
            finally rs.close()
        finally st.close()
      catch case e: SQLException => throw failure(e)

    def begin(): Unit =
      try c.setAutoCommit(false)
      catch case e: SQLException => throw failure(e)
    def commit(): Unit =
      try
        c.commit()
        c.setAutoCommit(true)
      catch
        case e: SQLException =>
          // 08xxx: the connection broke; whether COMMIT reached the server is unknown (4.5).
          throw failure(e, lost = Option(e.getSQLState).exists(_.startsWith("08")))
    def rollback(): Unit =
      try
        c.rollback()
        c.setAutoCommit(true)
      catch case e: SQLException => throw failure(e)

    def release(broken: Boolean): Unit =
      if released then throw new IllegalStateException("released twice")
      released = true
      if broken || c.isClosed then (try c.close() catch case _: SQLException => ())
      else
        val keep = JdbcSource.this.synchronized:
          if idle.size < maxIdle then
            idle.append(c)
            true
          else false
        if !keep then c.close()

object JdbcSource:
  private val cache = new java.util.concurrent.ConcurrentHashMap[String, (String, Vector[Int])]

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
