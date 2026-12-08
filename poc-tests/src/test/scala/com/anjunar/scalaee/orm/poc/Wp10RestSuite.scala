package com.anjunar.scalaee.orm.poc

import java.nio.charset.StandardCharsets.UTF_8

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.rs.{OrmSessionBinder, OrmUnitOfWork}
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.rs.runtime.RestApplication
import com.anjunar.scalaee.rs.runtime.memory.{InMemoryFloor, MemoryRequest, MemoryResponse}

/** WP10 with scala-ee-orm-rs (docs/uow/design.md 5): the REST unit of work on JAX-RS 1.1's stages. */
class Wp10RestSuite extends LabSuite:

  private def floor(): InMemoryFloor =
    val app = RestApplication.builder
      .resources(Reflection.of[NotesResource])
      .providers(Reflection.of[CommitRefusedMapper])
      .register(OrmUnitOfWork(db, c => SessionScope(locale = c.getHeaderString("X-Lang"))))
      .register(new OrmSessionBinder)
      .build()
    new InMemoryFloor(app)

  private def text(r: MemoryResponse): String = new String(r.body, UTF_8)

  private def call(f: InMemoryFloor, method: String, target: String): MemoryResponse =
    val r = f.call(MemoryRequest(method, target))
    assert(f.reports.isEmpty, s"$method $target reported ${f.reports}")
    r

  test("a write commits before the body is written; the body still loads lazily through the session"):
    val (ids, _) = fixture(1, 2)
    val id       = ids.head
    val f        = floor()
    val v        = version("orders", id)
    RestProbe.onWrite = () => s"version ${version("orders", id) - v}; note ${sql("select note from orders where id = $1::uuid", id.toString).head}"
    try
      val r = call(f, "POST", s"/wp10/notes/$id?note=streamed")
      assertEquals(r.status, 200)
      assertEquals(RestProbe.atWrite, "transaction false; version 1; note streamed", "committed before the first byte")
      assert(r.body.length > 100 * 1024)
      assert(text(r).endsWith("|lines 2"))
      assert(RestProbe.seen.nn.isClosed, "the unit ended after the body")
      assertEquals(version("orders", id), v + 1)
    finally RestProbe.onWrite = () => ""

  test("a commit that fails becomes the error response, never a 200; nothing is written"):
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    val f        = floor()
    val v        = version("orders", id)
    val r        = f.call(MemoryRequest("POST", s"/wp10/notes/$id/veto"))
    assertEquals((r.status, r.body.length), (500, 0), "the unmapped failure of the commit, without the method's entity")
    assertEquals(f.reports.map(_.getMessage), Seq("vetoed at commit"), "the floor reports the unmapped failure")
    f.clearReports()
    assertEquals(version("orders", id), v)
    assert(RestProbe.seen.nn.isClosed)
    val m = call(f, "POST", s"/wp10/notes/$id/refused")
    assertEquals((m.status, text(m)), (409, "commit refused: a rule of the application"), "a mapped failure of the commit is the response")
    assertEquals(version("orders", id), v)
    assert(RestProbe.seen.nn.isClosed)

  test("a read leaves no transaction open: GET in a read-only session; @ConsistentRead's transaction ends with the request"):
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    val f        = floor()
    val r        = f.call(MemoryRequest("GET", s"/wp10/notes/$id", "X-Lang" -> "de"))
    assertEquals(text(r), "read-only true; transaction false; note -")
    assertEquals(RestProbe.seen.nn.scope.locale, Some("de"))
    assert(RestProbe.seen.nn.isClosed)
    val c = call(f, "GET", s"/wp10/notes/$id/consistent")
    assertEquals(text(c), "read-only true; transaction true; note -")
    assert(RestProbe.seen.nn.isClosed && !RestProbe.seen.nn.inTransaction)
    val h = call(f, "HEAD", s"/wp10/notes/$id/consistent")
    assertEquals(h.status, 200)
    assert(RestProbe.seen.nn.isClosed && !RestProbe.seen.nn.inTransaction, "a HEAD reaches the end too")
    val open = sql("select count(*)::text from pg_stat_activity where datname = current_database() and state like 'idle in transaction%'")
    assertEquals(open.head, "0")

  test("an error rolls back: a status of 400 or more, an unmapped exception of the method"):
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    val f        = floor()
    val v        = version("orders", id)
    val c        = call(f, "POST", s"/wp10/notes/$id/conflict")
    assertEquals((c.status, text(c)), (409, "conflict"))
    assertEquals(version("orders", id), v)
    val t = f.call(MemoryRequest("POST", s"/wp10/notes/$id/throws"))
    assertEquals(t.status, 500)
    assertEquals(f.reports.map(_.getMessage), Seq("the method failed"))
    f.clearReports()
    assertEquals(version("orders", id), v)
    assert(RestProbe.seen.nn.isClosed)

  test("annotations choose the mode: @Transactional makes a GET write, @ReadOnly makes a POST read"):
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    val f        = floor()
    val v        = version("orders", id)
    val g        = call(f, "GET", s"/wp10/notes/$id/callback")
    assertEquals(text(g), "read-only false; transaction true; note callback")
    assertEquals(version("orders", id), v + 1)
    val p = call(f, "POST", s"/wp10/notes/$id/peek")
    assertEquals(text(p), "read-only true; transaction false; note callback")
