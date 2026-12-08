package com.anjunar.scalaee.orm.poc

import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

import com.anjunar.scalaee.cdi.context.ContextNotActiveException
import com.anjunar.scalaee.cdi.runtime.{Level, Validation}
import com.anjunar.scalaee.cdi.spi.Severity
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.cdi.{CurrentSession, OrmExtension}
import com.anjunar.scalaee.orm.rs.{OrmRest, OrmSessionBinder, OrmUnitOfWork}
import com.anjunar.scalaee.orm.servlet.{OrmFilter, OrmRequest}
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.rs.runtime.RestApplication
import com.anjunar.scalaee.rs.runtime.memory.{InMemoryFloor, MemoryRequest}
import com.anjunar.scalaee.rs.servlet.RestServlet
import com.anjunar.scalaee.servlet.DispatcherType
import com.anjunar.scalaee.servlet.container.Servlets
import com.anjunar.scalaee.servlet.http.{HttpServlet, HttpServletRequest, HttpServletResponse}
import com.anjunar.scalaee.servlet.testkit.ServletTestKit

/** WP10, CDI 6.1 (docs/uow/design.md 6.1): `CurrentSession` answers the request's unit of work's session, whichever
  * integration opened it; without a unit the request's own session, in the application's `SessionScopes`.
  */
class Wp10CurrentSuite extends LabSuite:

  private def described(name: String) =
    Reflection.registry.find("com.anjunar.scalaee.orm.poc." + name).getOrElse(throw new IllegalStateException("not described: " + name))

  private def kit(names: String*) = CdiTestKit.of(("OrmDatabases" +: names).map(described)*).extensions(OrmExtension())

  /** A servlet that reports whether `CurrentSession` is the filter's unit's session, and writes through it on POST. */
  private final class Probe(current: () => CurrentSession) extends HttpServlet:
    private def answer(rq: HttpServletRequest, rs: HttpServletResponse, write: Boolean): Unit =
      val unit = OrmRequest.session(rq)
      val s    = current().get
      val o    = s.get[Order](UUID.fromString(rq.getParameter("id").get))
      if write then
        o.note.set(Some("servlet"))
        s.save(o)
      rs.writer.write(s"same ${s eq unit}; read-only ${s.readOnly}; unit ${current().unit.isDefined}")
    override protected def doGet(rq: HttpServletRequest, rs: HttpServletResponse): Unit  = answer(rq, rs, write = false)
    override protected def doPost(rq: HttpServletRequest, rs: HttpServletResponse): Unit = answer(rq, rs, write = true)

  test("the servlet filter's unit: CurrentSession is its session, read-only on a GET; a POST through it commits"):
    OrmDatabases.source = source
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    kit().run { c =>
      val v = version("orders", id)
      c.inRequest:
        val server = ServletTestKit.deploy(
          Servlets.deployment
            .addFilter(Servlets.filter("orm", OrmFilter(c.select[Database].get, _ => SessionScope())))
            .addFilterUrlMapping("orm", "/*", DispatcherType.Request)
            .addServlet(Servlets.servlet("probe", new Probe(() => c.select[CurrentSession].get)).addMapping("/probe"))
        )
        try
          assertEquals(server.get(s"/probe?id=$id").text, "same true; read-only true; unit true")
          intercept[IllegalStateException](c.select[CurrentSession].get.get).getMessage match
            case m => assert(m.contains("has ended"), m)
        finally server.stop()
      c.inRequest:
        val server = ServletTestKit.deploy(
          Servlets.deployment
            .addFilter(Servlets.filter("orm", OrmFilter(c.select[Database].get, _ => SessionScope())))
            .addFilterUrlMapping("orm", "/*", DispatcherType.Request)
            .addServlet(Servlets.servlet("probe", new Probe(() => c.select[CurrentSession].get)).addMapping("/probe"))
        )
        try assertEquals(server.post(s"/probe?id=$id", "", "text/plain").text, "same true; read-only false; unit true")
        finally server.stop()
      assertEquals(version("orders", id), v + 1, "committed by the filter's unit")
    }

  test("the REST provider's unit: CurrentSession is its session; a write through it commits before the body"):
    OrmDatabases.source = source
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    kit().run { c =>
      val db  = c.select[Database].get
      val app = RestApplication.builder
        .resources(Reflection.of[NotesResource])
        .register(OrmUnitOfWork(db, _ => SessionScope()))
        .register(new OrmSessionBinder)
        .build()
      val f = new InMemoryFloor(app)
      RestProbe.current = () => c.select[CurrentSession].get.get
      try
        val v = version("orders", id)
        c.inRequest:
          val r = f.call(MemoryRequest("GET", s"/wp10/notes/$id/current"))
          assertEquals(new String(r.body, UTF_8), "same true; read-only true; transaction false; note -")
        c.inRequest:
          val w = f.call(MemoryRequest("POST", s"/wp10/notes/$id/current"))
          assertEquals(new String(w.body, UTF_8), "same true; read-only false; transaction true; note current")
        assertEquals(version("orders", id), v + 1)
        assert(f.reports.isEmpty, f.reports.toString)
      finally RestProbe.current = () => throw new IllegalStateException("no CDI here")
    }

  test("no unit: the request's own session in the application's SessionScopes; outside a request CDI refuses"):
    OrmDatabases.source = source
    kit("OrmScopes").run { c =>
      val own = c.inRequest:
        val current = c.select[CurrentSession].get
        assertEquals(current.unit, None)
        val s = current.get
        assertEquals((s.readOnly, s.inTransaction, s.scope.locale), (false, false, Some("fr")))
        assert(current.get eq s, "one session per request")
        s
      assert(own.isClosed, "closed with the request context")
      intercept[ContextNotActiveException](c.select[CurrentSession].get.get)
      // a unit opened outside any request context (a job) is left alone
      val job = new UnitOfWork(c.select[Database].get, SessionScope(), WorkMode.Read)
      job.end()
    }

  test("both mapped (F-ORS-1 fixed in JAX-RS 1.1): the REST provider joins the servlet filter's unit, which commits and ends it"):
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    val db       = new Database(source)
    var units    = Vector.empty[UnitOfWork]
    db.onUnitOfWork(u => units :+= u)
    val app = RestApplication.builder
      .resources(Reflection.of[NotesResource])
      .register(OrmUnitOfWork(db, _ => SessionScope()))
      .register(new OrmSessionBinder)
      .providers(Reflection.of[CommitRefusedMapper])
      .build()
    val server = ServletTestKit.deploy(
      Servlets.deployment
        .addFilter(Servlets.filter("orm", OrmFilter(db, _ => SessionScope())))
        .addFilterUrlMapping("orm", "/*", DispatcherType.Request)
        .addServlet(RestServlet.info(app))
    )
    RestProbe.onWrite = () => sql("select coalesce(note, '-') from orders where id = $1::uuid", id.toString).head.nn
    try
      val v = version("orders", id)
      val read = server.get(s"/wp10/notes/$id")
      assertEquals((read.status, read.text), (200, "read-only true; transaction false; note -"))
      assertEquals(units.size, 1, "one unit, the filter's")
      assert(RestProbe.seen eq units.last.session, "the resource got the filter's session")
      assert(units.last.ended, "ended by the filter")
      val written = server.post(s"/wp10/notes/$id?note=joined", "", "text/plain")
      assertEquals(written.status, 200)
      assertEquals(units.size, 2)
      assert(RestProbe.seen eq units.last.session)
      assertEquals(RestProbe.atWrite, "transaction true; -", "the filter commits after the body, not the provider before it")
      assertEquals(version("orders", id), v + 1, "committed once, by the filter")
      val peek = server.post(s"/wp10/notes/$id/peek", "", "text/plain")
      assertEquals(peek.status, 200, "@ReadOnly joins a write")
      val conflict = server.post(s"/wp10/notes/$id/conflict", "", "text/plain")
      assertEquals(conflict.status, 409)
      assertEquals(version("orders", id), v + 1, "a 409: the filter rolled back")
      val stronger = server.get(s"/wp10/notes/$id/callback")
      assertEquals(stronger.status, 500, "@Transactional on a GET behind a read unit: refused, not downgraded")
      assertEquals(version("orders", id), v + 1)
      val consistent = server.get(s"/wp10/notes/$id/consistent")
      assertEquals(consistent.status, 500, "@ConsistentRead needs a transaction the read unit has not")
      assert(units.forall(_.ended), "every unit ended")
      assert(OrmRest.refusal(WorkMode.Read, WorkMode.Write()).exists(_.contains("a write in a unit that only reads")))
      assertEquals(OrmRest.refusal(WorkMode.Write(), WorkMode.Read), None)
      assertEquals(OrmRest.refusal(WorkMode.Write(TransactionOptions(isolation = Some(Isolation.RepeatableRead))), WorkMode.ConsistentRead()), None)
      assert(OrmRest.refusal(WorkMode.Write(TransactionOptions(readOnly = true)), WorkMode.Write()).isDefined)
      assert(OrmRest.refusal(WorkMode.Write(), WorkMode.Write(TransactionOptions(isolation = Some(Isolation.Serializable)))).isDefined)
    finally
      server.stop()
      RestProbe.onWrite = () => ""

  test("F-AS24: CDI's validator (cdiValidate) accepts a deployment with the extension and a @Singleton Database producer"):
    val report = Validation.runSelected(Level.Deployment, Seq(described("OrmDatabases"), described("OrmScopes")), Seq(OrmExtension()))
    assertEquals(report.diagnostics.filter(_.severity == Severity.Error).map(d => s"${d.code} ${d.subject}: ${d.message}"), Vector.empty)
    assert(!report.diagnostics.exists(_.code == "C192"), report.diagnostics.toString)
    assert(report.beans.exists(_.contains("CurrentSession")), report.beans.mkString("\n"))

  test("two units in one request (the CDI request opens a second, unjoined) are refused"):
    OrmDatabases.source = source
    kit().run { c =>
      val db = c.select[Database].get
      c.inRequest:
        val first = new UnitOfWork(db, SessionScope(), WorkMode.Read)
        try
          val e = intercept[IllegalStateException](new UnitOfWork(db, SessionScope(), WorkMode.Write()))
          assert(e.getMessage.contains("second unit of work"), e.getMessage)
          assert(c.select[CurrentSession].get.get eq first.session)
        finally first.end()
    }
