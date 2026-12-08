package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.servlet.{OrmFilter, OrmRequest}
import com.anjunar.scalaee.servlet.DispatcherType
import com.anjunar.scalaee.servlet.container.Servlets
import com.anjunar.scalaee.servlet.http.{HttpServlet, HttpServletRequest, HttpServletResponse}
import com.anjunar.scalaee.servlet.testkit.ServletTestKit

/** WP10 (docs/uow/design.md 3, 4): the servlet filter's units of work, with a scope and a mode per request. */
class Wp10ServletSuite extends LabSuite:

  private var seen: Session = null

  private final class Notes extends HttpServlet:
    override protected def doGet(rq: HttpServletRequest, rs: HttpServletResponse): Unit =
      val s = OrmRequest.session(rq)
      seen = s
      rs.writer.write(s"read-only ${s.readOnly}; transaction ${s.inTransaction}; locale ${s.scope.locale.getOrElse("-")}; " +
        s"note ${s.get[Order](UUID.fromString(rq.getParameter("id").get)).note.get}")

    override protected def doPost(rq: HttpServletRequest, rs: HttpServletResponse): Unit =
      val s = OrmRequest.session(rq)
      seen = s
      val o = s.get[Order](UUID.fromString(rq.getParameter("id").get))
      o.note.set(rq.getParameter("note"))
      s.save(o)
      if rq.getParameter("conflict").isDefined then rs.status = 409
      rs.writer.write(s"transaction ${s.inTransaction}; unit ${OrmRequest.unit(rq).isDefined}")

  private def deploy() = ServletTestKit.deploy(
    Servlets.deployment
      .addFilter(Servlets.filter("orm", OrmFilter(db, rq => SessionScope(locale = rq.getParameter("lang")))))
      .addFilterUrlMapping("orm", "/*", DispatcherType.Request)
      .addServlet(Servlets.servlet("notes", new Notes).addMapping("/notes"))
  )

  test("a GET reads in a read-only session; a POST commits after the chain, a status of 400 or more rolls back"):
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    val server   = deploy()
    try
      val v = version("orders", id)
      val w = server.post(s"/notes?id=$id&note=one", "", "text/plain")
      assertEquals((w.status, w.text), (200, "transaction true; unit true"))
      assert(seen.isClosed)
      assertEquals(version("orders", id), v + 1)
      val c = server.post(s"/notes?id=$id&note=two&conflict=1", "", "text/plain")
      assertEquals(c.status, 409)
      assertEquals(version("orders", id), v + 1, "rolled back")
      val r = server.get(s"/notes?id=$id&lang=de")
      assertEquals(r.text, "read-only true; transaction false; locale de; note Some(one)")
      assert(seen.isClosed)
    finally server.stop()

  test("a unit of work by itself: consistent reads roll back, a write without beforeBody rolls back"):
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    val v        = version("orders", id)
    val read = new UnitOfWork(db, SessionScope(), WorkMode.ConsistentRead())
    assert(read.session.inTransaction && read.session.readOnly)
    read.beforeBody(failed = false)
    assert(read.session.inTransaction, "a read's transaction lasts until the end")
    read.end()
    assert(read.session.isClosed && read.ended)
    val lost = new UnitOfWork(db, SessionScope(), WorkMode.Write())
    val o    = lost.session.get[Order](id)
    o.note.set(Some("lost"))
    lost.session.save(o)
    lost.end()
    assertEquals(version("orders", id), v, "never committed")
    val kept = new UnitOfWork(db, SessionScope(), WorkMode.byMethod("put"))
    val k    = kept.session.get[Order](id)
    k.note.set(Some("kept"))
    kept.session.save(k)
    kept.beforeBody(failed = false)
    intercept[IllegalStateException](kept.beforeBody(failed = false))
    assertEquals(k.lines.size, 1, "a lazy load after the commit")
    kept.end()
    kept.end()
    assertEquals(version("orders", id), v + 1)
