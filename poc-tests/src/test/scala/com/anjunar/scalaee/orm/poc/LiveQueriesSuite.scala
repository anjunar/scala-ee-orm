package com.anjunar.scalaee.orm.poc

import java.util.UUID
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** Live queries (docs/ARCHITECTURE.md 8.5): when a body runs again and when it does not, on each database. */
abstract class LiveQueriesContract extends munit.FunSuite:
  protected var db: Database = null
  protected def open(): Database

  private val failures = new ConcurrentLinkedQueue[Throwable]

  override def beforeAll(): Unit =
    db = open()
    db.recreateSchema(Reflection.of[Manufacturer], Reflection.of[Product], Reflection.of[Customer], Reflection.of[Order],
      Reflection.of[W11Role], Reflection.of[W11Account], Reflection.of[W11Tag], Reflection.of[W11Doc],
      Reflection.of[W19Owner], Reflection.of[W19Account], Reflection.of[W19Token])
    db.liveSettings = LiveSettings(report = t => { val _ = failures.add(t) })

  override def beforeEach(context: BeforeEach): Unit = failures.clear()
  override def afterAll(): Unit                      = db.source.close()

  protected def until(what: String)(done: => Boolean): Unit =
    val end = System.nanoTime() + 10.seconds.toNanos
    while !done && System.nanoTime() < end do Thread.sleep(2)
    assert(done, s"$what; failures: ${failures.asScala.map(_.toString).mkString("; ")}")

  /** `query` is where it was after a while in which a run would have come. */
  protected def resting(query: LiveQuery)(work: => Unit): Unit =
    val before = query.runs
    work
    Thread.sleep(150)
    assertEquals(query.runs, before, "a run nobody needed")

  /** Whether `work` is worth a run to `query`. */
  protected def runs(query: LiveQuery)(work: => Unit): Unit =
    val before = query.runs
    work
    until("a run")(query.runs > before)
    settle(query)

  protected def settle(query: LiveQuery): Unit =
    var before = -1L
    while before != query.runs do
      before = query.runs
      Thread.sleep(120)

  protected def live(body: Session ?=> Unit): LiveQuery =
    val q = db.live(body)
    until("the first run")(q.runs > 0)
    settle(q)
    q

  protected def saved[T <: Root](root: T): T = db.session { Session.current.save(root); root }
  protected def customer(name: String): Customer = { val c = Customer(); c.name.set(name); saved(c) }
  protected def edit(id: UUID)(change: Customer => Unit): Unit = db.session:
    val c = Session.current.get[Customer](id)
    change(c)
    Session.current.save(c)

  test("a query runs again for an insert, an update and a delete, and shows them"):
    @volatile var names = Vector.empty[String]
    val q = live { names = Session.current.query[Customer].orderBy(_.name.asc).list.map(_.name.get) }
    val ada = customer("live-ada")
    until("the insert")(names.contains("live-ada"))
    edit(ada.id.get)(_.name.set("live-grace"))
    until("the update")(names.contains("live-grace") && !names.contains("live-ada"))
    db.session { val s = Session.current; s.delete(s.get[Customer](ada.id.get)) }
    until("the delete")(!names.contains("live-grace"))
    q.close()

  test("a transaction is told with its commit, once, and never where it rolls back"):
    val q = live { Session.current.query[Customer].count: Unit }
    db.session:
      Session.current.transaction:
        resting(q) { val c = Customer(); c.name.set("a"); Session.current.save(c) }
    until("the commit")(q.runs > 1)
    settle(q)
    resting(q):
      intercept[IllegalStateException]:
        db.session(Session.current.transaction { val c = Customer(); Session.current.save(c); throw new IllegalStateException("no") })
    q.close()

  test("many commits in a row are few runs, and the last one shows"):
    @volatile var n = 0L
    val q     = live { n = Session.current.query[Customer].count }
    val start = q.runs
    val total = n
    for i <- 1 to 200 do customer(s"burst $i")
    until("all of them")(n == total + 200)
    assert(q.runs - start < 100, s"${q.runs - start} runs for 200 commits")
    q.close()

  test("other tables are nobody's business; a referenced one that was read is"):
    val m = Manufacturer(); m.name.set("Acme"); saved(m)
    val p = Product(); p.manufacturer.set(Ref.of(m)); saved(p)
    @volatile var maker = ""
    val q = live { maker = Session.current.get[Product](p.id.get).manufacturer.get.get.name.get }
    assertEquals(maker, "Acme")
    resting(q)(customer("nobody"))
    db.session { val s = Session.current; val x = s.get[Manufacturer](m.id.get); x.name.set("Globex"); s.save(x) }
    until("the manufacturer's name")(maker == "Globex")
    q.close()

  test("an aggregate read by its id: not the others of its table, and an id that is not there yet"):
    val (a, b) = (customer("a"), customer("b"))
    val q = live { Session.current.get[Customer](a.id.get): Unit }
    resting(q)(edit(b.id.get)(_.name.set("b2")))
    resting(q)(customer("c"))
    runs(q)(edit(a.id.get)(_.name.set("a2")))
    q.close()

    val late = Customer()
    @volatile var there = false
    val waits = live { there = Session.current.find[Customer](late.id.get).isDefined }
    assert(!there)
    saved(late)
    until("the late one")(there)
    waits.close()

  test("owned entities and links count as their root's, whenever they are loaded"):
    val c     = customer("c")
    val order = Order(); order.customer.set(Ref.of(c)); order.lines.add(OrderLine()); saved(order)
    val other = Order(); other.customer.set(Ref.of(c)); other.lines.add(OrderLine()); saved(other)
    @volatile var quantities = Vector.empty[Int]
    val q = live { quantities = Session.current.get[Order](order.id.get).lines.snapshot.map(_.quantity.get).toVector }
    def set(id: UUID, n: Int) = db.session { val s = Session.current; val o = s.get[Order](id); o.lines(0).quantity.set(n); s.save(o) }
    set(order.id.get, 7)
    until("the line")(quantities == Vector(7))
    settle(q)
    resting(q)(set(other.id.get, 8))
    q.close()

    val roles   = Seq("r1", "r2").map { n => val r = W11Role(); r.name.set(n); saved(r) }
    val account = W11Account(); account.roles.add(Ref.of(roles.head)); saved(account)
    @volatile var names = Set.empty[String]
    val links = live { names = Session.current.get[W11Account](account.id.get).roles.snapshot.map(_.get.name.get).toSet }
    db.session { val s = Session.current; val a = s.get[W11Account](account.id.get); a.roles.add(Ref.of(roles(1))); s.save(a) }
    until("the link")(names == Set("r1", "r2"))
    db.session { val s = Session.current; val r = s.get[W11Role](roles(1).id.get); r.name.set("r3"); s.save(r) }
    until("the linked root")(names == Set("r1", "r3"))
    links.close()

  test("bulk statements: update, deleteWhere, elements, execute, forceIncrement, insert"):
    val c     = customer("bulk")
    val order = Order(); order.customer.set(Ref.of(c)); order.lines.add(OrderLine()); saved(order)
    val q     = live { Session.current.get[Order](order.id.get).lines.size: Unit }
    val s     = db.openSession()
    runs(q)(s.update[Order].set(_.note := Some("x")).where(_.note.isEmpty).execute(): Unit)
    runs(q)(s.elements[Order, OrderLine](_.lines).where((o, l) => l.quantity === 1).set((o, l) => l.quantity := 5).execute(): Unit)
    runs(q)(s.execute(sql"update orders set note = 'y'"): Unit)
    runs(q)(s.forceIncrement(s.get[Order](order.id.get)))
    resting(q)(s.execute(sql"""update "customer" set "name" = 'z'"""): Unit)
    val names = live { Session.current.query[Customer].select(_.name.col).list: Unit }
    runs(names)(s.insert { val x = Customer(); x.name.set("inserted"); x })
    runs(names)(s.deleteWhere[Customer](_.name === "inserted"): Unit)
    s.close()
    names.close()
    q.close()

  test("a statement of the application's own is live too"):
    @volatile var names = Vector.empty[String]
    val q = live { names = Session.current.rows(sql"select name from customer where name like 'own%' order by name").map(_.render) }
    customer("own 1")
    until("the row")(names.size == 1)
    q.close()

  test("rows a foreign key's cascade deletes, of another aggregate"):
    val owner   = saved { val o = W19Owner(); o.name.set("o"); o }
    val account = W19Account(); account.owner.set(Ref.of(owner)); account.note.set(Some("n"))
    val slot    = W19Slot(); slot.tag.set(Some("t")); account.slots.add(slot)
    saved(account)
    saved { val t = W19Token(); t.account.set(Ref.of(account)); t.slot.set(slot.id.get); t }
    @volatile var tokens = 0L
    val q = live { tokens = Session.current.query[W19Token].count }
    assertEquals(tokens, 1L)
    db.session { val s = Session.current; val a = s.get[W19Account](account.id.get); a.slots.clear(); s.save(a) }
    until("the token that went with the slot")(tokens == 0)
    q.close()

  test("a tenant's live query rests while another tenant writes"):
    val (one, two) = (SessionScope(tenant = Some("one")), SessionScope(tenant = Some("two")))
    @volatile var n = -1L
    val q = db.liveIn(one) { n = Session.current.query[W11Tag].count }
    until("the first run")(n == 0)
    settle(q)
    resting(q)(db.sessionIn(two) { Session.current.save(W11Tag()): Unit })
    db.sessionIn(one) { Session.current.save(W11Tag()): Unit }
    until("its own tenant's row")(n == 1)
    q.close()

  test("what is committed while the body runs is one more run"):
    val entered = new CountDownLatch(1)
    val go      = new CountDownLatch(1)
    @volatile var n = 0L
    val first = new AtomicInteger
    val total = db.session(Session.current.query[Customer].count)
    val q = db.live:
      val now = Session.current.query[Customer].count
      if first.getAndIncrement() == 0 then
        entered.countDown()
        go.await(5, TimeUnit.SECONDS)
      n = now
    entered.await(5, TimeUnit.SECONDS)
    customer("meanwhile 1"); customer("meanwhile 2")
    go.countDown()
    until("both")(n == total + 2)
    settle(q)
    assertEquals(first.get, 2)
    q.close()

  test("a failing body is reported, and runs again by itself or with the next change"):
    val tries = new AtomicInteger
    val q = db.live:
      Session.current.query[Customer].count: Unit
      if tries.incrementAndGet() < 3 then throw new IllegalStateException("not yet")
    until("the first report")(failures.size == 1)
    customer("helps")                        // long before the second is over
    until("the second report")(failures.size == 2)
    until("the third try, by itself")(q.runs == 1)
    assertEquals(tries.get, 3)
    q.close()

  test("closed is closed; refresh runs without a change"):
    val q = live { Session.current.query[Customer].count: Unit }
    runs(q)(q.refresh())
    q.close()
    resting(q) { customer("late"); q.refresh() }
    assert(q.isClosed)

  test("no more than atOnce run at a time, and each gets its turn"):
    val (now, most) = (new AtomicInteger, new AtomicInteger)
    val qs = (1 to 30).map(_ => db.live {
      most.accumulateAndGet(now.incrementAndGet(), math.max)
      Session.current.query[Customer].count: Unit
      Thread.sleep(3)
      now.decrementAndGet(): Unit
    })
    until("all of them")(qs.forall(_.runs > 0))
    assert(most.get <= db.liveSettings.atOnce, s"${most.get} at once")
    qs.foreach(_.close())

  test("the body only reads"):
    val q = db.live(Session.current.save(Customer()): Unit)
    until("the refusal")(!failures.isEmpty)
    assert(failures.peek.getMessage.contains("save in a live query"), failures.peek.getMessage)
    q.close()

  test("onChange hears tables and ids; changed reaches the live queries only"):
    val heard = new ConcurrentLinkedQueue[DataChange]
    val hears = db.onChange(c => heard.add(c): Unit)
    val c     = customer("told")
    assertEquals(heard.asScala.toList, List(DataChange(Map("customer" -> Some(Set(c.id.get))))))
    heard.clear()
    db.session(Session.current.transaction { Session.current.update[Customer].set(_.name := "x").execute(): Unit; customerIn("y") })
    assertEquals(heard.asScala.toList, List(DataChange(Map("customer" -> None))))
    val q = live { Session.current.get[Customer](c.id.get): Unit }
    heard.clear()
    runs(q)(db.changed(DataChange(Map("customer" -> Some(Set(c.id.get))))))
    resting(q)(db.changed(DataChange(Map("customer" -> Some(Set(UUID.randomUUID))))))
    runs(q)(db.changed(DataChange.everything))
    assert(heard.isEmpty)
    hears.close()
    customer("unheard")
    assert(heard.isEmpty)
    q.close()

  private def customerIn(name: String)(using s: Session): Unit = { val c = Customer(); c.name.set(name); s.save(c): Unit }

class LiveQueriesPostgresSuite extends LiveQueriesContract:
  protected def open(): Database =
    val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
    val admin  = new JdbcSource(server + "postgres?user=postgres")
    val c      = admin.lease()
    c.query("drop database if exists orm_live with (force)", Nil)
    c.query("create database orm_live", Nil)
    c.release(false)
    admin.close()
    new Database(new JdbcSource(server + "orm_live?user=postgres"))

class LiveQueriesSqliteSuite extends LiveQueriesContract:
  protected def open(): Database =
    val dir = java.nio.file.Paths.get("target", "sqlite")
    java.nio.file.Files.createDirectories(dir)
    val file = dir.resolve("orm_live.db")
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    new Database(SqliteJdbcSource.file(file), dialect = Sqlite.dialect)

class DataChangeSuite extends munit.FunSuite:
  private val (a, b) = (UUID.randomUUID, UUID.randomUUID)

  test("a change comes back from its text"):
    for c <- Seq(DataChange.everything, DataChange(Map.empty), DataChange(Map("t" -> None, "u\"v" -> Some(Set(a, b))), Some("ten\"ant"))) do
      assertEquals(DataChange.parse(c.render), c)

  test("another text is refused"):
    for t <- Seq("", "[]", "{}", """{"rows":[]}""", """{"rows":{"t":["x"]}}""", """{"rows":{"t":1}}""", """{"rows":{},"tenant":1}""") do
      intercept[IllegalArgumentException](DataChange.parse(t))

  test("two changes in one: ids together, a whole table wins, too many ids are the whole table"):
    val both = DataChange(Map("t" -> Some(Set(a)), "u" -> Some(Set(a)))).and(DataChange(Map("t" -> Some(Set(b)), "u" -> None, "v" -> None)))
    assertEquals(both, DataChange(Map("t" -> Some(Set(a, b)), "u" -> None, "v" -> None)))
    def many = DataChange(Map("t" -> Some(Set.fill(600)(UUID.randomUUID))))
    assertEquals(many.and(many), DataChange(Map("t" -> None)))
    assert(both.and(DataChange.everything).isEverything)
