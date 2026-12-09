package com.anjunar.scalaee.orm.conformance

import scala.scalajs.js
import scala.scalajs.js.wasm.JSPI.allowOrphanJSAwait

import com.anjunar.scalaee.orm.Session
import com.anjunar.scalaee.orm.node.NodePgSource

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
