package com.anjunar.scalaee.orm.poc

import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.duration.*

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** Two servers of one application on one PostgreSQL database (docs/ARCHITECTURE.md 8.5.3): each with a `Database`, a
  * source and a relay of its own, as two processes would have.
  */
class ChangeRelaySuite extends munit.FunSuite:
  private val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")

  private final class Node(name: String):
    val source   = new JdbcSource(server + s"orm_relay?user=postgres&ApplicationName=$name")
    val db       = new Database(source)
    val failures = new ConcurrentLinkedQueue[Throwable]
    db.liveSettings = LiveSettings(report = t => { val _ = failures.add(t) })
    val relay = ChangeRelay(db, source, "orm_relay_test")
    def close(): Unit = { relay.close(); source.close() }

  private def until(what: String)(done: => Boolean): Unit =
    val end = System.nanoTime() + 10.seconds.toNanos
    while !done && System.nanoTime() < end do Thread.sleep(2)
    assert(done, what)

  private def settle(q: LiveQuery): Unit =
    until("the first run")(q.runs > 0)
    var before = -1L
    while before != q.runs do
      before = q.runs
      Thread.sleep(200)

  private var a, b: Node = null

  override def beforeAll(): Unit =
    val admin = new JdbcSource(server + "postgres?user=postgres")
    val c     = admin.lease()
    c.query("drop database if exists orm_relay with (force)", Nil)
    c.query("create database orm_relay", Nil)
    c.release(false)
    admin.close()
    a = new Node("relay_a")
    b = new Node("relay_b")
    a.db.recreateSchema(Reflection.of[Customer], Reflection.of[W11Tag], Reflection.of[SpTag])
    until("both listen")(a.relay.isListening && b.relay.isListening)

  override def afterAll(): Unit = { a.close(); b.close() }

  private def customer(at: Node, name: String): UUID = at.db.session:
    val c = Customer(); c.name.set(name); Session.current.save(c); c.id.get

  test("a commit on one server runs the live queries of the other, and its own once"):
    @volatile var (here, there) = (0L, 0L)
    val qa = a.db.live { here = Session.current.query[Customer].count }
    val qb = b.db.live { there = Session.current.query[Customer].count }
    settle(qa); settle(qb)
    val (ra, rb) = (qa.runs, qb.runs)
    customer(a, "x")
    until("both")(here == 1 && there == 1)
    settle(qa); settle(qb)
    assertEquals((qa.runs - ra, qb.runs - rb), (1L, 1L))
    customer(b, "y")
    until("both again")(here == 2 && there == 2)
    qa.close(); qb.close()

  test("ids travel: another aggregate of the table is no run over there"):
    val (x, y) = (customer(a, "x"), customer(a, "y"))
    val q = b.db.live { Session.current.get[Customer](x): Unit }
    settle(q)
    val before = q.runs
    def rename(id: UUID) = a.db.session { val s = Session.current; val c = s.get[Customer](id); c.name.set(c.name.get + "!"); s.save(c) }
    rename(y)
    settle(q)
    assertEquals(q.runs, before)
    rename(x)
    until("its own")(q.runs == before + 1)
    q.close()

  test("more ids than a message takes are the whole table"):
    @volatile var n = 0L
    val q = b.db.live { n = Session.current.query[Customer].count }
    settle(q)
    val before = n
    a.db.session(Session.current.saveAll((1 to 500).map(i => { val c = Customer(); c.name.set(s"m$i"); c })))
    until("all of them")(n == before + 500)
    q.close()

  test("a transaction that rolls back is told nobody"):
    val q = b.db.live { Session.current.query[Customer].count: Unit }
    settle(q)
    val before = q.runs
    intercept[IllegalStateException](a.db.session(Session.current.transaction { Session.current.save(Customer()); throw new IllegalStateException("no") }))
    settle(q)
    assertEquals(q.runs, before)
    q.close()

  test("tenants: only their own"):
    val (one, two) = (SessionScope(tenant = Some("one")), SessionScope(tenant = Some("two")))
    @volatile var n = -1L
    val q = b.db.liveIn(one) { n = Session.current.query[W11Tag].count }
    settle(q)
    val before = q.runs
    a.db.sessionIn(two)(Session.current.save(W11Tag()): Unit)
    settle(q)
    assertEquals(q.runs, before)
    a.db.sessionIn(one)(Session.current.save(W11Tag()): Unit)
    until("its own")(n == 1)
    q.close()

  test("spaces: only their own, and none is lost where many change at once"):
    def in(space: UUID) = SessionScope(tenant = Some("one"), space = Some(space))
    val (g, h) = (UUID.randomUUID(), UUID.randomUUID())
    @volatile var n = -1L
    val q = b.db.liveIn(in(g)) { n = Session.current.query[SpTag].count }
    settle(q)
    val before = q.runs
    a.db.sessionIn(in(h))(Session.current.save(SpTag()): Unit)
    settle(q)
    assertEquals(q.runs, before)
    a.db.sessionIn(in(g))(Session.current.save(SpTag()): Unit)
    until("its own")(n == 1)
    settle(q)
    // more spaces than a server keeps apart while it sends: this one's is among them, first or last
    for order <- Seq((0 until 200).map(i => if i == 0 then g else UUID.randomUUID()), (0 until 200).map(i => if i == 199 then g else UUID.randomUUID())) do
      val now = n
      for x <- order do a.db.sessionIn(in(x))(Session.current.save(SpTag()): Unit)
      until("its own among many")(n == now + 1)
      settle(q)
    q.close()

  test("a connection the server ends is opened again, and what was missed is caught up with"):
    @volatile var n = 0L
    val q = b.db.live { n = Session.current.query[Customer].count }
    settle(q)
    val before = n
    val c = a.source.lease()
    c.query("select pg_terminate_backend(pid)::text from pg_stat_activity where application_name = 'relay_b' and query like 'listen%'", Nil)
    c.release(false)
    until("it is gone")(!b.relay.isListening)
    customer(a, "missed")
    until("it is back")(b.relay.isListening)
    until("the missed one")(n == before + 1)
    assert(!b.failures.isEmpty, "the loss is reported")
    customer(a, "heard")
    until("the next one")(n == before + 2)
    q.close()

  test("a server that starts says that anything may have changed"):
    val q = b.db.live { Session.current.query[Customer].count: Unit }
    settle(q)
    val before = q.runs
    val third  = new Node("relay_c")
    until("the greeting")(q.runs > before)
    third.close()
    q.close()

  test("a message nobody here can read is still a change"):
    val q = b.db.live { Session.current.query[Customer].count: Unit }
    settle(q)
    for text <- Seq("hello", """{"from":"x","change":{"news":1}}""") do
      val before = q.runs
      val c      = a.source.lease()
      c.query("select pg_notify('orm_relay_test', $1::text)::text", Seq(text))
      c.release(false)
      until(text)(q.runs > before)
      settle(q)
    q.close()

  test("closed, it neither hears nor tells"):
    val third = new Node("relay_d")
    until("it listens")(third.relay.isListening)
    third.relay.close()
    val q = third.db.live { Session.current.query[Customer].count: Unit }
    settle(q)
    val before = q.runs
    customer(a, "unheard")
    settle(q)
    assertEquals(q.runs, before)
    q.close()
    third.close()
    val c = a.source.lease()
    until("its connection is gone")(c.query("select count(*)::text from pg_stat_activity where application_name = 'relay_d'", Nil).head == "0")
    c.release(false)
