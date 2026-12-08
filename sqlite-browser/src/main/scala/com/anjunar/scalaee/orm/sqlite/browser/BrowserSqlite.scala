package com.anjunar.scalaee.orm.sqlite.browser

import scala.scalajs.js
import scala.scalajs.js.annotation.JSImport

import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.spi.{ConnectionSource, DbConnection, SqlFailure}

/** The ORM's databases are open in another tab (Q-O17, 14.5 point 3): one tab holds a VFS directory, through the Web
  * Lock `scala-ee-orm:<directory>` (the VFS `opfs-sahpool` holds every file of its directory open, so it is the unit).
  */
final class OpenInAnotherTab(val directory: String)
    extends RuntimeException(s"the databases of $directory are open in another tab; one tab at a time holds them (14.5)")

/** The ORM in the browser (Q-O17, 14.5): SQLite compiled to WebAssembly (`@sqlite.org/sqlite-wasm`), its synchronous
  * API in a Web Worker, so the direct-style `Session` runs on it without JSPI; the database in the origin private file
  * system through the VFS `opfs-sahpool`, which needs no `COOP`/`COEP` headers. Opening is asynchronous (loading the
  * WebAssembly module, the VFS, the lock); everything after it is synchronous.
  *
  * {{{
  * // in a module worker (`then` needs Reflection 1.0.1's plug-in in a described module, F-B1)
  * BrowserSqlite.open("app.db").`then`[Unit] { source =>
  *   val db = new Database(source, dialect = Sqlite.dialect)
  *   …
  * }
  * }}}
  */
object BrowserSqlite:
  @js.native
  @JSImport("@sqlite.org/sqlite-wasm", JSImport.Default)
  private def sqlite3InitModule(): js.Promise[js.Dynamic] = js.native

  /** Opens `file` in OPFS for this tab: takes the Web Lock `scala-ee-orm:<directory>` and holds it as long as the
    * worker lives. If another tab holds it, the promise fails with [[OpenInAnotherTab]], or waits for it with
    * `waitForLock`. `directory` is the VFS's directory in OPFS, one per application of an origin; `fresh` deletes the
    * file first (tests).
    */
  def open(file: String, waitForLock: Boolean = false, directory: String = ".scala-ee-orm", fresh: Boolean = false)
      : js.Promise[BrowserSqliteSource] =
    new js.Promise[BrowserSqliteSource]((resolve, reject) => {
      def ok(s: BrowserSqliteSource): Unit = { resolve(s); () }
      def fail(e: Any): Unit             = { reject(e); () }
      val locks = js.Dynamic.global.navigator.locks
      val opts  = js.Dynamic.literal(ifAvailable = !waitForLock)
      val held: js.Function1[js.Any, js.Promise[Unit]] = lock =>
        if lock == null then
          fail(new OpenInAnotherTab(directory))
          js.Promise.resolve[Unit](())
        else
          // the lock is held until this promise settles: never once the database is open, so as long as the worker
          // lives; a failed opening lets it go
          var let: () => Unit = () => ()
          val forever = new js.Promise[Unit]((res, _) => let = () => { res(()); () })
          def failHeld(e: Any): Unit = { let(); fail(e) }
          sqlite3InitModule().`then`[Unit] { (sqlite3: js.Dynamic) =>
            sqlite3.installOpfsSAHPoolVfs(js.Dynamic.literal(directory = directory)).asInstanceOf[js.Promise[js.Dynamic]]
              .`then`[Unit] { (pool: js.Dynamic) =>
                try
                  // the pool knows its files by absolute path
                  if fresh then
                    val path = if file.startsWith("/") then file else "/" + file
                    for suffix <- Seq("", "-journal", "-wal") do pool.unlink(path + suffix)
                  ok(new BrowserSqliteSource(js.Dynamic.newInstance(pool.OpfsSAHPoolDb)(file)))
                catch case e: Throwable => failHeld(e)
              }
              .`catch`[Unit]((e: Any) => failHeld(e))
            ()
          }.`catch`[Unit]((e: Any) => failHeld(e))
          forever
      locks.request(s"scala-ee-orm:$directory", opts, held)
      ()
    })

  /** A transient database in memory (tests, the main thread, Node.js): no OPFS, no lock. */
  def memory(): js.Promise[BrowserSqliteSource] =
    sqlite3InitModule().`then`[BrowserSqliteSource]((sqlite3: js.Dynamic) =>
      new BrowserSqliteSource(js.Dynamic.newInstance(sqlite3.oo1.DB)(":memory:", "c")))

/** One connection to a sqlite-wasm database (an `oo1.DB`), set up as the other SQLite sources (foreign keys,
  * `case_sensitive_like`, `BEGIN IMMEDIATE`). A worker has one connection: a lease during a transaction gets the same
  * one and so joins the transaction, which a single-threaded worker can only do from inside it.
  */
final class BrowserSqliteSource(db: js.Dynamic) extends ConnectionSource:
  override def singleConnection: Boolean = true
  private val cache = scala.collection.mutable.HashMap.empty[String, Int]

  private def exec(sql: String): Unit =
    try db.exec(sql)
    catch case e: js.JavaScriptException => throw BrowserSqliteSource.failure(e)

  exec("pragma foreign_keys = on")
  exec("pragma case_sensitive_like = on")

  private val conn = new DbConnection:
    def query(sql: String, parameters: Seq[String]): Vector[String | Null] =
      val n    = cache.getOrElseUpdate(sql, BrowserSqliteSource.highestParameter(sql))
      val bind = js.Array[js.Any]()
      var i    = 0
      while i < n do
        bind.push(if i < parameters.size && parameters(i) != null then parameters(i) else null)
        i += 1
      val asJson = sql.startsWith(Sqlite.RowsAsJson)
      val opts   = js.Dynamic.literal(sql = sql, rowMode = if asJson then "object" else "array", returnValue = "resultRows")
      if n > 0 then opts.bind = bind
      try
        val rows = db.exec(opts).asInstanceOf[js.Array[js.Any]]
        if asJson then rows.iterator.map(r => js.JSON.stringify(r): String | Null).toVector
        else rows.iterator.map { r =>
          val a = r.asInstanceOf[js.Array[js.Any]]
          if a.length == 0 || a(0) == null || js.isUndefined(a(0)) then null else a(0).toString
        }.toVector
      catch case e: js.JavaScriptException => throw BrowserSqliteSource.failure(e)
    def begin(): Unit    = exec("begin immediate")
    override def beginReadOnly(): Unit = exec("begin deferred")
    def commit(): Unit   = exec("commit")
    def rollback(): Unit = exec("rollback")
    def release(broken: Boolean): Unit = ()

  def lease(): DbConnection = conn

  override def close(): Unit = db.close()

object BrowserSqliteSource:
  /** The highest `?n` of a text outside literals: sqlite-wasm binds exactly as many. */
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
    5 -> "SQLITE_BUSY", 19 -> "SQLITE_CONSTRAINT", 275 -> "SQLITE_CONSTRAINT_CHECK", 787 -> "SQLITE_CONSTRAINT_FOREIGNKEY",
    1299 -> "SQLITE_CONSTRAINT_NOTNULL", 1555 -> "SQLITE_CONSTRAINT_PRIMARYKEY", 2067 -> "SQLITE_CONSTRAINT_UNIQUE",
    517 -> "SQLITE_BUSY_SNAPSHOT", 1 -> "SQLITE_ERROR")

  private[browser] def failure(e: js.JavaScriptException): SqlFailure =
    val d    = e.exception.asInstanceOf[js.Dynamic]
    val code = d.selectDynamic("resultCode")
    val name =
      if js.typeOf(code) == "number" then
        val n = code.asInstanceOf[Double].toInt
        names.getOrElse(n, s"SQLITE_$n")
      else "SQLITE_ERROR"
    new SqlFailure(name, None, d.selectDynamic("message").toString, e)
