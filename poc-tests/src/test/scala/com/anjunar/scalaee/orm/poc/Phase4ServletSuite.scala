package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.servlet.{OrmFilter, OrmRequest}
import com.anjunar.scalaee.servlet.DispatcherType
import com.anjunar.scalaee.servlet.container.Servlets
import com.anjunar.scalaee.servlet.http.{HttpServlet, HttpServletRequest, HttpServletResponse}
import com.anjunar.scalaee.servlet.testkit.ServletTestKit

/** Phase 4 (docs/phase4/report.md): the servlet module (8.3, Servlet XR-S7) on Servlet's in-memory engine. */
class Phase4ServletSuite extends LabSuite:

  private var seen: Session = null

  private final class Notes extends HttpServlet:
    override protected def doPost(rq: HttpServletRequest, rs: HttpServletResponse): Unit =
      val s = OrmRequest.session(rq)
      seen = s
      val o = s.get[Order](UUID.fromString(rq.getParameter("id").get))
      o.note.set(rq.getParameter("note"))
      s.save(o)
      if rq.getParameter("fail").isDefined then throw new IllegalStateException("abort")
      rs.writer.write(s"saved in transaction ${s.inTransaction}")

  private final class Later extends HttpServlet:
    override protected def doGet(rq: HttpServletRequest, rs: HttpServletResponse): Unit =
      val ctx = rq.startAsync()
      ctx.start {
        val s = OrmRequest.session(rq)
        seen = s
        rs.writer.write(s"open ${!s.isClosed}; lines ${s.get[Order](UUID.fromString(rq.getParameter("id").get)).lines.size}")
        ctx.complete()
      }

  private def deploy(transactional: Boolean) = ServletTestKit.deploy(
    Servlets.deployment
      .addFilter(Servlets.filter("orm", new OrmFilter(db, transactional)).setAsyncSupported(true))
      .addFilterUrlMapping("orm", "/*", DispatcherType.Request)
      .addServlet(Servlets.servlet("notes", new Notes).addMapping("/notes"))
      .addServlet(Servlets.servlet("later", new Later).setAsyncSupported(true).addMapping("/later"))
  )

  test("a session per request, closed after it; transactional: committed, or rolled back when the servlet throws"):
    val (ids, _) = fixture(1, 2)
    val id       = ids.head
    val server   = deploy(transactional = true)
    try
      val v = version("orders", id)
      val r = server.post(s"/notes?id=$id&note=one", "", "text/plain")
      assertEquals(r.status, 200, r.text)
      assertEquals(r.text, "saved in transaction true")
      assert(seen.isClosed, "closed after the request")
      assertEquals(version("orders", id), v + 1)
      val first = seen
      val f = server.post(s"/notes?id=$id&note=two&fail=1", "", "text/plain")
      assertEquals(f.status, 500)
      assert(!(seen eq first), "a new session per request")
      assertEquals(version("orders", id), v + 1, "rolled back")
    finally server.stop()

  test("an asynchronous request keeps its session until it completes"):
    val (ids, _) = fixture(1, 3)
    val server   = deploy(transactional = false)
    try
      val r = server.get(s"/later?id=${ids.head}")
      assertEquals(r.text, "open true; lines 3")
      assert(seen.isClosed, "closed when the asynchronous context completed")
    finally server.stop()
