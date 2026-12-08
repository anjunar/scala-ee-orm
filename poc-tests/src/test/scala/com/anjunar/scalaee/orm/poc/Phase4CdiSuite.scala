package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.cdi.{CurrentSession, OrmExtension}
import com.anjunar.scalaee.reflection.Reflection

/** Phase 4 (docs/phase4/report.md): the CDI module (8.3, 10.4) in Scala EE CDI's test kit against the laboratory. */
class Phase4CdiSuite extends LabSuite:

  private def described(name: String) =
    Reflection.registry.find("com.anjunar.scalaee.orm.poc." + name).getOrElse(throw new IllegalStateException("not described: " + name))

  private def kit = CdiTestKit
    .of(Seq("OrderDesk", "SaveLog", "OrmDatabases").map(described)*)
    .extensions(OrmExtension())

  test("the request's session: one per request, opened on use, closed with the request"):
    OrmDatabases.source = source
    kit.run { c =>
      var first: Session = null
      c.inRequest:
        val current = c.select[CurrentSession].get
        assert(!current.isOpen)
        first = current.get
        assert(current.get eq first)
        assert(!first.isClosed)
      assert(first.isClosed, "closed with the request context")
      c.inRequest:
        assert(!(c.select[CurrentSession].get.get eq first), "a new request, a new session")
    }

  test("@Transactional: commit after the method, rollback when it throws; Saved events after the commit only"):
    OrmDatabases.source = source
    val (ids, _) = fixture(1, 2)
    val id       = ids.head
    kit.run { c =>
      c.inRequest:
        val desk = c.select[OrderDesk].get
        assert(desk.inTransaction(), "the interceptor began a transaction")
        val v = version("orders", id)
        assert(desk.annotate(id, "one"))
        assertEquals(version("orders", id), v + 1, "committed")
        assertEquals(c.select[SaveLog].get.heard(), List("Updated Order in transaction false"))
        intercept[IllegalStateException](desk.annotateThenFail(id, "two"))
        assertEquals(version("orders", id), v + 1, "rolled back")
        assertEquals(c.select[SaveLog].get.heard().size, 1, "no event after a rollback")
        assert(!c.select[CurrentSession].get.get.inTransaction)
    }
