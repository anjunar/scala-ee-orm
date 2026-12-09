package com.anjunar.scalaee.orm.conformance

import scala.collection.mutable
import scala.scalajs.js
import scala.scalajs.js.wasm.JSPI.allowOrphanJSAwait

import com.anjunar.scalaee.cdi.context.{Contexts, RequestContextController}
import com.anjunar.scalaee.cdi.inject.{Produces, Singleton}
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.http.*
import com.anjunar.scalaee.http.spi.{Suspension, SuspensionInterceptor}
import com.anjunar.scalaee.orm.{Database, SessionScope}
import com.anjunar.scalaee.orm.cdi.{CurrentSession, OrmExtension}
import com.anjunar.scalaee.orm.servlet.OrmFilter
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.reflection.annotation.reflect
import com.anjunar.scalaee.servlet.DispatcherType
import com.anjunar.scalaee.servlet.container.*
import com.anjunar.scalaee.servlet.http.{HttpServlet, HttpServletRequest, HttpServletResponse}

/** The application's database for CDI: a `@Singleton` producer over the program's source. */
@reflect @Singleton object WebDatabases:
  var source: ConnectionSource = null
  @Produces @Singleton def database: Database = new Database(source)

/** G2 through the web stack (1.1, WP5, P4-F1; G5): two requests on Servlet's container under `ServerOptions.DirectStyle`
  * on Node.js linked to WebAssembly with JSPI. The ORM's filter opens a unit of work per request; the servlet reaches
  * the session through CDI's request-scoped `CurrentSession`; every statement suspends the request's turn on
  * node-postgres. The second request starts while the first waits for the database, and each sees its own session after
  * every suspension (Servlet 7.4's way 2: every suspension inside `Contexts.unbound`).
  */
object WebStack:

  private def setup(controller: () => RequestContextController): RequestSetupAction = new RequestSetupAction:
    def turn[T](request: HttpServletRequestHandle, first: Boolean)(body: => T): T =
      if first then
        Contexts.unbound {
          val c = controller()
          c.activate()
          try body
          finally if !request.request.isAsyncStarted then c.deactivate()
        }
      else body

  def run(source: ConnectionSource): String =
    WebDatabases.source = source
    val described = Reflection.registry.find("com.anjunar.scalaee.orm.conformance.WebDatabases")
      .getOrElse(throw new IllegalStateException("WebDatabases is not described"))
    val c     = CdiTestKit.of(described).extensions(OrmExtension()).start()
    val way2  = new SuspensionInterceptor:
      def around[T](suspend: () => T): T = Contexts.unbound(suspend())
    Suspension.addInterceptor(way2)
    val trace = mutable.ArrayBuffer.empty[String]
    val servlet = new HttpServlet:
      override protected def doGet(rq: HttpServletRequest, rs: HttpServletResponse): Unit =
        val id      = rq.getHeader("X-Id").getOrElse("?")
        serve(id, rq, rs)
      private def serve(id: String, rq: HttpServletRequest, rs: HttpServletResponse): Unit =
        val current = c.select[CurrentSession].get
        val s       = current.get
        trace += s"$id start"
        val n = s.query[COrder].count
        trace += s"$id counted"
        val lines = s.query[COrder].list.head.lines.size
        trace += s"$id loaded"
        val same = current.get eq s
        rs.contentType = "text/plain"
        rs.writer.write(s"${n + lines} read-only ${s.readOnly} unit ${current.unit.isDefined} same ${same}")
    val db      = c.select[Database].get
    val manager = Servlets.newContainer().addDeployment(Servlets.deployment
      .addRequestSetupAction(setup(() => c.select[RequestContextController].get))
      .addFilter(Servlets.filter("orm", OrmFilter(db, _ => SessionScope())))
      .addFilterUrlMapping("orm", "/*", DispatcherType.Request)
      .addServlet(Servlets.servlet("orders", servlet).addMapping("/orders")))
    manager.deploy()
    val server = HttpServer.builder
      .addHttpListener(0, "127.0.0.1")
      .setOption(ServerOptions.DirectStyle, true)
      .setHandler(manager.start())
      .build()
    val before = Suspension.suspensions
    try
      val listeners = js.await(toPromise(server.start()))
      val port      = listeners.head.address.port
      def get(id: String): js.Promise[String] =
        val init = js.Dynamic.literal(headers = js.Dynamic.literal("X-Id" -> id))
        js.Dynamic.global.fetch(s"http://127.0.0.1:$port/orders", init).asInstanceOf[js.Promise[js.Dynamic]]
          .`then`[String]((r: js.Dynamic) => r.text().asInstanceOf[js.Promise[String]])
      val both = js.await(js.Promise.all(js.Array(get("a"), get("b"))))
      val overlapped = trace.indexOf("b start") >= 0 && trace.indexOf("b start") < trace.indexOf("a loaded")
      val answers    = both.toSeq.map(_.split(' ').drop(1).mkString(" ")).distinct
      s"wasm: two interleaved requests through Servlet's direct style, the ORM's filter and CDI's CurrentSession: " +
        s"results equal ${both(0).takeWhile(_ != ' ') == both(1).takeWhile(_ != ' ')}, ${answers.mkString("; ")}, " +
        s"the second started before the first ended $overlapped, every request suspended ${Suspension.suspensions - before >= 2}"
    finally
      js.await(toPromise(server.stop()))
      manager.stop()
      Suspension.removeInterceptor(way2)
      c.close()

  private def toPromise[T](f: scala.concurrent.Future[T]): js.Promise[T] =
    import scala.scalajs.js.JSConverters.*
    import scala.concurrent.ExecutionContext.Implicits.global
    f.toJSPromise