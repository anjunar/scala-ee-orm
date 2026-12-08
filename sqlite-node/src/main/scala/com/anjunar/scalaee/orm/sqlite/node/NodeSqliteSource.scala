package com.anjunar.scalaee.orm.sqlite.node

import scala.collection.mutable
import scala.scalajs.js
import scala.scalajs.js.annotation.JSImport

import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.spi.{ConnectionSource, DbConnection, SqlFailure}

@js.native
@JSImport("node:sqlite", "DatabaseSync")
private class DatabaseSync(path: String, options: js.Object) extends js.Object:
  def exec(sql: String): Unit                  = js.native
  def prepare(sql: String): js.Dynamic         = js.native
  def close(): Unit                            = js.native

/** The connection source over `node:sqlite` (14.4, `scala-ee-orm-sqlite-node`), built into Node.js (22.5 or later;
  * nothing to install). Its API is synchronous: the direct-style `Session` needs no suspension, so a program linked to
  * plain JavaScript runs it, as does one linked to WebAssembly (10.1). As `SqliteJdbcSource`: connections to one
  * database file, each with foreign keys on, WAL, a busy timeout and `case_sensitive_like`, transactions
  * `BEGIN IMMEDIATE`; statements prepared once per connection, `?n` parameters bound up to the text's highest, the first
  * column of every row as text; `Session.rows` as JSON objects by column name. A failure's `sqlState` is SQLite's
  * extended result code by name.
  */
final class NodeSqliteSource(path: String, maxIdle: Int = 4) extends ConnectionSource:
  private val idle = mutable.ArrayDeque.empty[NodeSqliteSource.Conn]

  def lease(): DbConnection =
    val c = if idle.isEmpty then open() else idle.removeHead()
    new Leased(c)

  private def open(): NodeSqliteSource.Conn =
    val db = new DatabaseSync(path, js.Dynamic.literal(enableForeignKeyConstraints = true))
    try
      db.exec("pragma foreign_keys = on")
      db.exec("pragma journal_mode = wal")
      db.exec("pragma busy_timeout = 5000")
      db.exec("pragma case_sensitive_like = on")
    catch case e: js.JavaScriptException => throw NodeSqliteSource.failure(e)
    new NodeSqliteSource.Conn(db)

  override def close(): Unit =
    idle.foreach(c => try c.db.close() catch case _: Throwable => ())
    idle.clear()

  private final class Leased(c: NodeSqliteSource.Conn) extends DbConnection:
    private var released = false

    def query(sql: String, parameters: Seq[String]): Vector[String | Null] =
      try
        val (st, n) = c.prepared(sql)
        val args = js.Array[js.Any]()
        var i = 0
        while i < n do
          args.push(if i < parameters.size && parameters(i) != null then parameters(i) else null)
          i += 1
        if sql.startsWith(Sqlite.RowsAsJson) then
          st.setReturnArrays(false)
          val rows = st.applyDynamic("all")(args.toSeq*).asInstanceOf[js.Array[js.Object]]
          rows.iterator.map(r => js.JSON.stringify(r): String | Null).toVector
        else
          st.setReturnArrays(true)
          val rows = st.applyDynamic("all")(args.toSeq*).asInstanceOf[js.Array[js.Array[js.Any]]]
          rows.iterator.map { r =>
            if r.length == 0 || r(0) == null || js.isUndefined(r(0)) then null else r(0).toString
          }.toVector
      catch case e: js.JavaScriptException => throw NodeSqliteSource.failure(e)

    private def exec(sql: String): Unit =
      try c.db.exec(sql) catch case e: js.JavaScriptException => throw NodeSqliteSource.failure(e)

    def begin(): Unit    = exec("begin immediate")
    override def beginReadOnly(): Unit = exec("begin deferred")
    def commit(): Unit   = exec("commit")
    def rollback(): Unit = exec("rollback")

    def release(broken: Boolean): Unit =
      if released then throw new IllegalStateException("released twice")
      released = true
      if broken || idle.size >= maxIdle then (try c.db.close() catch case _: Throwable => ())
      else idle.append(c)

object NodeSqliteSource:
  private[node] final class Conn(val db: DatabaseSync):
    private val statements = mutable.HashMap.empty[String, (js.Dynamic, Int)]
    def prepared(sql: String): (js.Dynamic, Int) =
      statements.getOrElseUpdate(sql, (db.prepare(sql), highestParameter(sql)))

  /** The highest `?n` of a text, outside its string literals and quoted names: the parameters to bind (node:sqlite
    * refuses more).
    */
  def highestParameter(sql: String): Int =
    var max = 0
    var i   = 0
    while i < sql.length do
      val ch = sql.charAt(i)
      if ch == '\'' || ch == '"' then
        val end = sql.indexOf(ch, i + 1)
        i = if end < 0 then sql.length else end + 1
      else if ch == '?' then
        var j = i + 1
        while j < sql.length && sql.charAt(j).isDigit do j += 1
        if j > i + 1 then max = math.max(max, sql.substring(i + 1, j).toInt)
        i = j
      else i += 1
    max

  private val names = Map(
    5    -> "SQLITE_BUSY",
    19   -> "SQLITE_CONSTRAINT",
    275  -> "SQLITE_CONSTRAINT_CHECK",
    787  -> "SQLITE_CONSTRAINT_FOREIGNKEY",
    1299 -> "SQLITE_CONSTRAINT_NOTNULL",
    1555 -> "SQLITE_CONSTRAINT_PRIMARYKEY",
    2067 -> "SQLITE_CONSTRAINT_UNIQUE",
    517  -> "SQLITE_BUSY_SNAPSHOT",
    1    -> "SQLITE_ERROR"
  )

  private[node] def failure(e: js.JavaScriptException): SqlFailure =
    val d    = e.exception.asInstanceOf[js.Dynamic]
    val code = d.selectDynamic("errcode")
    val name =
      if js.typeOf(code) == "number" then
        val n = code.asInstanceOf[Double].toInt
        names.getOrElse(n, s"SQLITE_$n")
      else "SQLITE_ERROR"
    new SqlFailure(name, None, d.selectDynamic("message").toString, e)
