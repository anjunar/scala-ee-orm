package com.anjunar.scalaee.orm.conformance

import scala.collection.mutable
import scala.scalajs.js
import scala.scalajs.js.wasm.JSPI.allowOrphanJSAwait

import com.anjunar.scalaee.cdi.context.{Contexts, RequestContextController}
import com.anjunar.scalaee.cdi.inject.{Produces, Singleton}
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.http.*
import com.anjunar.scalaee.http.spi.{Suspension, SuspensionInterceptor}
import com.anjunar.scalaee.orm.{Database, Session, SessionScope}
import com.anjunar.scalaee.orm.cdi.{CurrentSession, OrmExtension}
import com.anjunar.scalaee.orm.rs.{OrmRest, OrmSessionBinder, OrmUnitOfWork}
import com.anjunar.scalaee.orm.servlet.OrmFilter
import com.anjunar.scalaee.orm.spi.{ConnectionSource, Waits}
import com.anjunar.scalaee.rs.{GET, HeaderParam, Path}
import com.anjunar.scalaee.rs.runtime.RestApplication
import com.anjunar.scalaee.rs.servlet.RestServlet
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.reflection.annotation.reflect
import com.anjunar.scalaee.servlet.DispatcherType
import com.anjunar.scalaee.servlet.container.*
import com.anjunar.scalaee.servlet.http.{HttpServlet, HttpServletRequest, HttpServletResponse}

/** The application's database for CDI: a `@Singleton` producer over the program's source. */
@reflect @Singleton object WebDatabases:
  var source: ConnectionSource = null
  @Produces @Singleton def database: Database = new Database(source)

/** The REST entry's resource: the session as a parameter (the REST unit's) against CDI's `CurrentSession` after every
  * wait for the database.
  */
@reflect @Path("orders")
class WebOrders:
  @GET def count(session: Session, @HeaderParam("X-Id") id: String): String =
    WebStack.served(id, session, () => WebStack.current())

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

  private val trace = mutable.ArrayBuffer.empty[String]
  private[conformance] var current: () => CurrentSession = () => throw new IllegalStateException("no CDI here")

  /** One request's work: two queries and a lazy load, each a wait for the database; then whether CDI's
    * `CurrentSession` still answers the request's session.
    */
  private[conformance] def served(id: String, session: Session, current: () => CurrentSession): String =
    trace += s"$id start"
    val n = session.query[COrder].count
    trace += s"$id counted"
    val lines = session.query[COrder].list.head.lines.size
    trace += s"$id loaded"
    val c = current()
    s"${n + lines} read-only ${session.readOnly} unit ${c.unit.isDefined} same ${c.get eq session}"

  /** Both entries: the servlet filter's (`OrmFilter`, the servlet reading `CurrentSession`), then the REST provider's
    * alone (`OrmUnitOfWork` behind JAX-RS's servlet, no `OrmFilter`, the filter's registration removed first, so that
    * only the provider's own registration serves).
    */
  def run(source: ConnectionSource): Seq[String] =
    val viaFilter = once(source, rest = false)
    Waits.remove(OrmFilter.suspension)
    val gone = Waits.size == 0
    val viaRest = once(source, rest = true)
    val single  = Waits.size == 1
    Waits.remove(OrmRest.suspension)
    Seq(viaFilter, viaRest + s", registered once $single after none $gone")

  private def once(source: ConnectionSource, rest: Boolean): String =
    WebDatabases.source = source
    trace.clear()
    val described = Reflection.registry.find("com.anjunar.scalaee.orm.conformance.WebDatabases")
      .getOrElse(throw new IllegalStateException("WebDatabases is not described"))
    val c     = CdiTestKit.of(described).extensions(OrmExtension()).start()
    val way2  = new SuspensionInterceptor:
      def around[T](suspend: () => T): T = Contexts.unbound(suspend())
    Suspension.addInterceptor(way2)
    current = () => c.select[CurrentSession].get
    val servlet = new HttpServlet:
      override protected def doGet(rq: HttpServletRequest, rs: HttpServletResponse): Unit =
        val id      = rq.getHeader("X-Id").getOrElse("?")
        val current = c.select[CurrentSession].get
        val answer  = served(id, current.get, () => current)
        rs.contentType = "text/plain"
        rs.writer.write(answer)
    val db      = c.select[Database].get
    val base    = Servlets.deployment.addRequestSetupAction(setup(() => c.select[RequestContextController].get))
    val deployment =
      if rest then
        val app = RestApplication.builder
          .resources(Reflection.of[WebOrders])
          .register(OrmUnitOfWork(db, _ => SessionScope()))
          .register(new OrmSessionBinder)
          .build()
        base.addServlet(Servlets.servlet("rest", new RestServlet(app)).addMapping("/*"))
      else
        base
          .addFilter(Servlets.filter("orm", OrmFilter(db, _ => SessionScope())))
          .addFilterUrlMapping("orm", "/*", DispatcherType.Request)
          .addServlet(Servlets.servlet("orders", servlet).addMapping("/orders"))
    val manager = Servlets.newContainer().addDeployment(deployment)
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
      val through = if rest then "JAX-RS's servlet and the ORM's REST provider without the filter" else "the ORM's filter"
      s"wasm: two interleaved requests through Servlet's direct style, $through and CDI's CurrentSession: " +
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