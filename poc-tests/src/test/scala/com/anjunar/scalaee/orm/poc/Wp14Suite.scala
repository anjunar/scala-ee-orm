package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.reflection.Reflection

/** WP14 (docs/wp14/report.md): `BeforeSave`, `BeforeDelete`, `AfterLoad`. */
class Wp14Suite extends LabSuite:

  private val roots = Seq(Reflection.of[W14Doc], Reflection.of[W14Plain])
  private def log(): Vector[String] = { val v = W14Log.calls.toVector; W14Log.calls.clear(); v }
  private def part(l: String) = { val p = W14Part(); p.label.set(l); p }

  test("before a save: the new and changed parts, then the root; what they set is written; an unchanged save calls nothing"):
    db.recreateSchema(roots*)
    log()
    val id = db.session:
      val d = W14Doc(); d.title.set(" Hello World "); d.parts.add(part("a")); d.parts.add(part("b"))
      Session.current.save(d); d.id.get
    assertEquals(log(), Vector("part insert a", "part insert b", "doc insert  Hello World "))
    assertEquals(sql("select key || ' ' || stamped from wp14_doc where id = $1::uuid", id.toString), Vector("hello world 1"))
    assertEquals(sql("select string_agg(label || stamped, ',' order by label) from wp14_part"), Vector("a1,b1"))
    db.session:
      val s = Session.current
      val d = s.get[W14Doc](id)
      d.parts.snapshot
      log()
      val n0 = s.statementCount
      assertEquals(s.save(d), false, "unchanged")
      assertEquals((log(), s.statementCount - n0), (Vector.empty, 0), "no call, no statement")
      d.parts(1).label.set("B")
      assert(s.save(d))
      assertEquals(log(), Vector("part update B", "doc update  Hello World "), "the changed part, then the root")
      assertEquals(d.stamped.get, 2)
      d.parts.add(part("c")); d.title.set("Bye")
      s.save(d)
      assertEquals(log(), Vector("part insert c", "doc update Bye"))
    assertEquals(sql("select key || ' ' || stamped from wp14_doc where id = $1::uuid", id.toString), Vector("bye 3"))
    assertEquals(sql("select string_agg(label || stamped, ',' order by label) from wp14_part"), Vector("B2,a1,c1"))

  test("after a load: roots and parts, by get, query and a collection loaded on access; derived state; a read-only session"):
    db.recreateSchema(roots*)
    val id = db.session:
      val d = W14Doc(); d.title.set("one two three"); d.parts.add(part("p")); Session.current.save(d); d.id.get
    log()
    db.session:
      val s = Session.current
      val d = s.get[W14Doc](id)
      assertEquals((log(), d.words), (Vector("doc load one two three"), 3))
      d.parts.snapshot
      assertEquals(log(), Vector("part load p"))
      assertEquals(s.save(d), false, "derived state is no change")
    db.session:
      Session.current.query[W14Doc].list
      assertEquals(log(), Vector("doc load one two three"))
    db.readOnlySession:
      Session.current.get[W14Doc](id)
      assertEquals(log(), Vector("doc load one two three"))

  test("before a delete: the root; a bulk delete calls nothing"):
    db.recreateSchema(roots*)
    val (a, b) = db.session:
      val s = Session.current
      val x = W14Doc(); x.title.set("x"); s.save(x)
      val y = W14Doc(); y.title.set("y"); s.save(y)
      (x.id.get, y.id.get)
    db.session:
      val s = Session.current
      val x = s.get[W14Doc](a)
      log()
      s.delete(x)
      assertEquals(log(), Vector("doc delete x"))
      assertEquals(s.deleteWhere[W14Doc](_.id === b), 1)
      assertEquals(log(), Vector.empty)

  test("only an aggregate with a BeforeSave class diffs twice"):
    assert(db.hasBeforeSave(db.mappingOf(Reflection.of[W14Doc])))
    assert(!db.hasBeforeSave(db.mappingOf(Reflection.of[W14Plain])))
    assert(!db.hasBeforeSave(db.mappingOf(Reflection.of[Order])))