package com.anjunar.scalaee.orm.poc

import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

import com.anjunar.scalaee.cdi.context.ContextNotActiveException
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.cdi.{CurrentSession, OrmExtension}
import com.anjunar.scalaee.orm.rs.{OrmSessionBinder, OrmUnitOfWork}
import com.anjunar.scalaee.orm.servlet.{OrmFilter, OrmRequest}
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.rs.runtime.RestApplication
import com.anjunar.scalaee.rs.runtime.memory.{InMemoryFloor, MemoryRequest}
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

  test("two units in one request (the servlet filter and the REST provider both mapped) are refused"):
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
