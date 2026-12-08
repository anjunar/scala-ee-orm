package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.cdi.event.TransactionPhase
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.cdi.{CurrentSession, OrmExtension, OrmTransactionServices}
import com.anjunar.scalaee.orm.spi.{ConnectionSource, DbConnection, SqlFailure}
import com.anjunar.scalaee.reflection.Reflection

/** WP10 (docs/uow/design.md 6.2, 6.3): CDI's transactional observers over the ORM's `TransactionServices`, and the
  * options of `@Transactional`, in CDI's test kit against the laboratory.
  */
class Wp10CdiSuite extends LabSuite:

  private def described(name: String) =
    Reflection.registry.find("com.anjunar.scalaee.orm.poc." + name).getOrElse(throw new IllegalStateException("not described: " + name))

  private def kit = CdiTestKit
    .of(Seq("PhaseLog", "PingDesk", "OutsideDesk", "OptionDesk", "OrmDatabases").map(described)*)
    .extensions(OrmExtension())

  test("observers: before the commit, then after success; after failure on a rollback; at once without a transaction"):
    OrmDatabases.source = source
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    kit.run { c =>
      c.inRequest:
        val log  = c.select[PhaseLog].get
        val desk = c.select[PingDesk].get
        val v    = version("orders", id)
        desk.ping(1, id, fail = false)
        val ok = log.heard()
        assertEquals(ok.head, "in progress 1")
        assert(ok.indexOf("before 1") > 0 && ok.indexOf("before 1") < ok.indexOf("success 1"), ok.mkString(", "))
        assertEquals(ok.toSet, Set("in progress 1", "before 1", "success 1", "completion 1"))
        assertEquals(version("orders", id), v + 1)
        log.clear()
        intercept[IllegalArgumentException](desk.ping(2, id, fail = true))
        assertEquals(log.heard().toSet, Set("in progress 2", "failure 2", "completion 2"))
        assertEquals(version("orders", id), v + 1, "rolled back")
        log.clear()
        c.select[OutsideDesk].get.ping(3)
        assertEquals(log.heard().toSet, Set("in progress 3", "before 3", "success 3", "failure 3", "completion 3"),
          "no transaction: every observer at once (S 9.4.5)")
    }

  test("a failing observer breaks no commit: BeforeCompletion has no veto, AfterSuccess runs after it"):
    OrmDatabases.source = source
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    kit.run { c =>
      c.inRequest:
        val log  = c.select[PhaseLog].get
        val desk = c.select[PingDesk].get
        val v    = version("orders", id)
        desk.ping(98, id, fail = false)
        assertEquals(version("orders", id), v + 1, "committed despite the BeforeCompletion observer")
        assert(log.heard().contains("success 98"))
        desk.ping(99, id, fail = false)
        assertEquals(version("orders", id), v + 2, "committed; the AfterSuccess observer failed afterwards")
        assert(log.heard().contains("completion 99"))
    }

  test("a commit with an unknown outcome reaches AfterCompletion only"):
    val lost = new ConnectionSource:
      def lease(): DbConnection =
        val c = source.lease()
        new DbConnection:
          def query(sql: String, parameters: Seq[String]) = c.query(sql, parameters)
          def begin(): Unit                              = c.begin()
          def commit(): Unit =
            c.rollback()
            throw new SqlFailure("08006", None, "the connection broke during COMMIT", null, lostDuringCommit = true)
          def rollback(): Unit                = c.rollback()
          def release(broken: Boolean): Unit  = c.release(broken)
    val s = new Database(lost).openSession()
    val current = new CurrentSession:
      def get: Session    = s
      def isOpen: Boolean = true
    val services = new OrmTransactionServices(current)
    val log      = scala.collection.mutable.ArrayBuffer.empty[String]
    assert(!services.isActive)
    intercept[CommitUnknown]:
      s.transaction:
        assert(services.isActive)
        for p <- Seq(TransactionPhase.AfterSuccess, TransactionPhase.AfterFailure, TransactionPhase.AfterCompletion) do
          services.register(p, () => log += p.toString)
    assertEquals(log.toList, List("AfterCompletion"))

  test("@RequiresNew runs in a new session, @ReadOnly refuses a save"):
    OrmDatabases.source = source
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    kit.run { c =>
      c.inRequest:
        val current       = c.select[CurrentSession].get
        val outer         = current.get
        val (inner, inTx) = c.select[OptionDesk].get.inNew()
        assert(!(inner eq outer) && inTx, "its own session, in a transaction")
        assert(inner.isClosed, "closed after the call")
        assert(current.get eq outer, "the request's session again")
        val v = version("orders", id)
        intercept[IllegalArgumentException]:
          outer.transaction:
            c.select[OptionDesk].get.saveInNew(id, "kept")
            throw new IllegalArgumentException("the outer one fails")
        assertEquals(version("orders", id), v + 1, "the inner transaction committed")
        assertEquals(c.select[OptionDesk].get.tryWrite(id), "refused")
    }
