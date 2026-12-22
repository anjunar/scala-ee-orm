package com.anjunar.scalaee.orm.conformance

import scala.scalajs.js
import scala.scalajs.js.wasm.JSPI.allowOrphanJSAwait

import scala.concurrent.duration.*

import com.anjunar.scalaee.orm.{Database, DatabaseError, Session, TransactionOptions, sql}
import com.anjunar.scalaee.orm.node.NodePgSource
import com.anjunar.scalaee.orm.spi.SqlFailure

/** G2 on Node.js linked to WebAssembly with JSPI: the slice through node-postgres, the same direct-style `Session` as on
  * the JVM; the program is one `js.async` turn, every statement an orphan `js.await` below it (10.1). Then two turns
  * interleaved, each with its own session, both suspended at once (the request situation of Servlet's direct style).
  * Argument: a connection string.
  */
object WasmMain:
  def main(args: Array[String]): Unit =
    val conn = args.headOption.getOrElse("postgres://postgres@127.0.0.1:54329/orm_conf")
    val done = js.async {
      val source = NodePgSource(conn, max = 4)
      try
        Conformance.run(source, println)
        interleaved(source)
        WebStack.run(source).foreach(println)
        lostConnections(conn)
        timedOut(source)
      finally source.close()
    }
    val failed: js.Function1[Any, Unit | js.Thenable[Unit]] = e =>
      System.err.println(s"the program failed: $e")
      js.Dynamic.global.process.exitCode = 1
    done.`catch`[Unit](failed)

  /** Two turns, each loading in a session of its own; each suspends while the other goes on. */
  private def interleaved(source: NodePgSource): Unit =
    val db    = new com.anjunar.scalaee.orm.Database(source)
    val trace = js.Array[String]()
    def turn(name: String): js.Promise[Int] = js.async {
      db.session:
        val s = Session.current
        trace.push(s"$name start")
        val n = s.query[COrder].count.toInt
        trace.push(s"$name counted")
        val o = s.query[COrder].list.head
        val lines = o.lines.size
        trace.push(s"$name loaded")
        n + lines
    }
    val both = js.Promise.all(js.Array(turn("a"), turn("b")))
    val r    = js.await(both)
    val starts = trace.indexOf("b start") < trace.indexOf("a loaded")
    println(s"wasm: two interleaved turns, results equal ${r(0) == r(1)}, the second started before the first ended $starts")

  /** A statement runs past its transaction's time-out: the server ends it, by the limits its version has
    * (`Dialect.begin`), and the pool's next connection works.
    */
  private def timedOut(source: NodePgSource): Unit =
    val db = new Database(source)
    val t0 = System.nanoTime()
    val ended =
      try db.session:
        Session.current.transactionWith(TransactionOptions(timeout = Some(300.millis))):
          Session.current.rows(sql"select pg_sleep(20)::text as t")
          false
      catch case _: DatabaseError => (System.nanoTime() - t0).nanos < 10.seconds
    val next = db.session(Session.current.rows(sql"select 1 as one")).size == 1
    println(s"wasm: a statement past its transaction's time-out is ended by the server $ended, then the next works $next")

  /** The database ends the pool's connections, as its restart does: once while they are idle, once while one is leased
    * between two statements. Node ends a process whose 'error' event nobody hears, so this line shows that it lives on,
    * and that the pool gives a new connection afterwards.
    */
  private def lostConnections(conn: String): Unit =
    val name   = "orm_conf_lost"
    val source = new NodePgSource(js.Dictionary[js.Any]("connectionString" -> conn, "max" -> 2, "application_name" -> name))
    val admin  = NodePgSource(conn, max = 1)
    def ask(sql: String, from: NodePgSource): String | Null =
      val c = from.lease()
      try c.query(sql, Nil).head
      finally c.release(false)
    def endAll(): Unit =
      ask(s"select count(pg_terminate_backend(pid)) from pg_stat_activity where application_name = '$name'", admin): Unit
      js.await(new js.Promise[Unit]((done, _) => { js.timers.setTimeout(200)(done(())): Unit }))
    try
      ask("select 1", source): Unit
      endAll()
      val idle   = ask("select 1", source) == "1"
      val leased = source.lease()
      leased.query("select 1", Nil): Unit
      endAll()
      val failed =
        try { leased.query("select 1", Nil); "no failure" }
        catch case e: SqlFailure => e.sqlState
      leased.release(true)
      val next = ask("select 1", source) == "1"
      println(s"wasm: connections the database ended: after an idle one the next works $idle, a leased one's statement fails with $failed, then the next works $next")
    finally
      source.close()
      admin.close()
