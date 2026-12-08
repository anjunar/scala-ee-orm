package com.anjunar.scalaee.orm.poc

import java.nio.charset.StandardCharsets.UTF_8

import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.cdi.{CurrentSession, OrmExtension}
import com.anjunar.scalaee.orm.json.OrmJson.VersionCheck
import com.anjunar.scalaee.orm.rs.{OrmSessionBinder, OrmUnitOfWork, StaleAggregateMapper, VersionRequiredMapper}
import com.anjunar.scalaee.orm.rs.json.{OrmEntityLoader, OrmVersionCheck, StaleProblemsMapper}
import com.anjunar.scalaee.property.path.PropertyPath
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.rs.json.mapper.JsonMapperFeature
import com.anjunar.scalaee.rs.runtime.RestApplication
import com.anjunar.scalaee.rs.runtime.memory.{InMemoryFloor, MemoryRequest}

/** A-O14 (the stack plan, for `scala-ee-orm-rs`): JAX-RS's JSON module over the ORM. The target of a prepared change is
  * loaded through the request's unit of work (`OrmEntityLoader`, by CDI's `CurrentSession`), its version is checked
  * before the mapper plans (`OrmVersionCheck`, per application and per root), and the method reads the state before
  * the document (`Session.loadedValue`, `Session.pendingChanges`).
  */
class Ao14Suite extends LabSuite:

  private def described(name: String) =
    Reflection.registry.find("com.anjunar.scalaee.orm.poc." + name).getOrElse(throw new IllegalStateException("not described: " + name))

  private def kit() = CdiTestKit.of(described("OrmDatabases")).extensions(OrmExtension())

  private def floor(c: com.anjunar.scalaee.cdi.testkit.TestContainer, check: OrmVersionCheck, staleProblems: Boolean = true): InMemoryFloor =
    val db  = c.select[Database].get
    val b0  = RestApplication.builder
      .resources(Reflection.of[ChangedOrders])
      .providers(Reflection.of[StaleAggregateMapper], Reflection.of[VersionRequiredMapper])
    val app = (if staleProblems then b0.providers(Reflection.of[StaleProblemsMapper]) else b0)
      .register(OrmUnitOfWork(db, _ => SessionScope()))
      .register(new OrmSessionBinder)
      .register(JsonMapperFeature(VersionedOrders.mapper).loader(OrmEntityLoader.cdi(c.select[CurrentSession].get)).check(check))
      .build()
    new InMemoryFloor(app)

  private def put(f: InMemoryFloor, id: Any, body: String): (Int, String) =
    val r = f.call(MemoryRequest.withBody("PUT", s"/ao14/orders/$id", body, "content-type" -> "application/json"))
    (r.status, new String(r.body, UTF_8))

  test("a prepared change: the target through the request's unit, the state before the document, saved once"):
    OrmDatabases.source = source
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    val v        = version("orders", id)
    kit().run { c =>
      val f = floor(c, new OrmVersionCheck())
      val (status, body) = c.inRequest(put(f, id, s"""{"version":$v,"note":"ao14"}"""))
      assertEquals(status, 200, body)
      assertEquals(body, s"""same true; prior Some(None); pending note null -> "ao14"; version ${v + 1}""")
      assertEquals(version("orders", id), v + 1)
      assertEquals(c.inRequest(put(f, java.util.UUID.randomUUID(), """{"note":"x"}"""))._1, 404, "an unknown id")
    }

  test("the version rule before the mapper: a stale document 409; Required per root 428; the application's rule otherwise"):
    OrmDatabases.source = source
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    val v        = version("orders", id)
    kit().run { c =>
      val f = floor(c, new OrmVersionCheck())
      val (s1, b1) = c.inRequest(put(f, id, s"""{"version":${v - 1},"note":"stale"}"""))
      assertEquals(s1, 409, b1)
      assert(b1.contains(s"the document was read at version ${v - 1}, the aggregate is at $v"), b1)
      assertEquals(c.inRequest(put(f, id, """{"note":"no version"}"""))._1, 200, "IfPresent: none asks nothing")
      val strict = floor(c, new OrmVersionCheck().forRoot[Order](VersionCheck.Required))
      assertEquals(c.inRequest(put(strict, id, """{"note":"none"}"""))._1, 428)
      val rule = new OrmVersionCheck(VersionCheck.Required).forRoot[Order](VersionCheck.IfPresent)
      assertEquals(rule.ruleFor(Order()), VersionCheck.IfPresent, "the root's rule before the application's")
      assertEquals(rule.ruleFor(Customer()), VersionCheck.Required)
    }

  test("the state before: loadedValue and pendingChanges answer the snapshot and the diff without a statement"):
    val (ids, _) = fixture(1, 1)
    db.session:
      val s = Session.current
      val o = s.get[Order](ids.head)
      o.note.set(Some("changed"))
      o.status.set(OrderStatus.values.find(_ != o.status.get).get)
      val before = s.statementCount
      val pending = s.pendingChanges(o)
      assertEquals(s.statementCount, before, "no statement")
      assertEquals(pending.flatMap(_.properties.map(_.property)).toSet, Set("note", "status"))
      assertEquals(s.loadedValue(o, "note"), Some(None))
      assertEquals(s.loadedValue(o, PropertyPath[Order](_.status)), Some(OrderStatus.Open))
      intercept[IllegalArgumentException](s.loadedValue(o, "lines"))
      assertEquals(s.loadedValue(Order(), "note"), None, "a new order has no snapshot")
      assertEquals(s.pendingChanges(Order()).map(_.kind), Vector(ChangeKind.Inserted))
      s.save(o)
      assertEquals(s.pendingChanges(o), Vector.empty, "saved: nothing pending")
      assertEquals(s.loadedValue(o, "note"), Some(Some("changed")))

  test("the mapper's hook without the ORM's check: its problem `stale` is 409, through StaleProblemsMapper and through JAX-RS itself without it"):
    OrmDatabases.source = source
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    val v        = version("orders", id)
    kit().run { c =>
      val off = new OrmVersionCheck(VersionCheck.Off)
      val (s1, b1) = c.inRequest(put(floor(c, off), id, s"""{"version":${v - 1},"note":"stale"}"""))
      assertEquals(s1, 409, b1)
      assert(b1.contains(s"the document was read at version ${v - 1}, the aggregate is at $v") && b1.contains("stale"), b1)
      assertEquals(c.inRequest(put(floor(c, off, staleProblems = false), id, s"""{"version":${v - 1},"note":"stale"}"""))._1, 409, "JAX-RS maps the mapper's stale problem natively")
      val (s2, b2) = c.inRequest(put(floor(c, off), id, """{"note":7}"""))
      assertEquals(s2, 400, b2)
      assertEquals(version("orders", id), v, "nothing saved")
    }

  test("without CDI: OrmEntityLoader.onThread finds the unit OrmUnitOfWork opened for the request"):
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    val v        = version("orders", id)
    val app = RestApplication.builder
      .resources(Reflection.of[ChangedOrders])
      .providers(Reflection.of[StaleAggregateMapper], Reflection.of[VersionRequiredMapper], Reflection.of[StaleProblemsMapper])
      .register(OrmUnitOfWork(db, _ => SessionScope()))
      .register(new OrmSessionBinder)
      .register(JsonMapperFeature(VersionedOrders.mapper).loader(OrmEntityLoader.onThread(db)).check(new OrmVersionCheck()))
      .build()
    val f = new InMemoryFloor(app)
    val (status, body) = put(f, id, s"""{"version":$v,"note":"no cdi"}""")
    assertEquals(status, 200, body)
    assert(body.startsWith("same true;"), body)
    assertEquals(version("orders", id), v + 1)
    assertEquals(put(f, id, s"""{"version":$v,"note":"stale"}""")._1, 409)
    assertEquals(UnitOfWork.current(db), None, "the request's unit ended, the thread holds nothing")

  test("UnitOfWork.current: the open unit of this thread and database, the one before it after it ends"):
    assertEquals(UnitOfWork.current(db), None)
    val outer = new UnitOfWork(db, SessionScope(), WorkMode.Read)
    assert(UnitOfWork.current(db).exists(_ eq outer))
    val inner = new UnitOfWork(db, SessionScope(), WorkMode.Read)
    assert(UnitOfWork.current(db).exists(_ eq inner))
    val other = new Database(source)
    assertEquals(UnitOfWork.current(other), None, "another database's")
    var elsewhere: Option[UnitOfWork] = Some(outer)
    val t = new Thread(() => elsewhere = UnitOfWork.current(db)); t.start(); t.join()
    assertEquals(elsewhere, None, "another thread's")
    inner.end()
    assert(UnitOfWork.current(db).exists(_ eq outer))
    outer.end()
    assertEquals(UnitOfWork.current(db), None)
