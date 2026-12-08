package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.property.Property
import com.anjunar.scalaee.reflection.Reflection

/** AP0 on PostgreSQL 19 (docs/ap0/report.md): the Order slice through pgJDBC on the JVM. Needs the laboratory cluster
  * (127.0.0.1:54329, user postgres, trust) or SCALA_EE_ORM_URL; creates the database `orm_ap0` if missing.
  */
class Ap0Suite extends munit.FunSuite:
  private val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
  private val url    = sys.env.getOrElse("SCALA_EE_ORM_URL", server + "orm_ap0?user=postgres")

  private var source: JdbcSource = null
  private var db: Database       = null

  override def beforeAll(): Unit =
    val admin = new JdbcSource(server + "postgres?user=postgres")
    val c     = admin.lease()
    if c.query("select datname from pg_database where datname = 'orm_ap0'", Nil).isEmpty then
      c.query("create database orm_ap0", Nil)
    c.release(false)
    admin.close()
    source = new JdbcSource(url)
    db = new Database(source)
    db.recreateSchema(Reflection.of[Manufacturer], Reflection.of[Product], Reflection.of[Customer], Reflection.of[Order])

  override def afterAll(): Unit = source.close()

  /** One raw statement, as another writer would send it. */
  private def sql(text: String, params: String*): Vector[String | Null] =
    val c = source.lease()
    try c.query(text, params) finally c.release(false)

  private def version(table: String, id: UUID): Long = sql(s"select version::text from $table where id = $$1::uuid", id.toString).head.nn.toLong

  /** A fixture: `n` products of two manufacturers, a customer, and `orders` orders of `lines` lines each. */
  private def fixture(orders: Int, lines: Int): (Seq[UUID], Seq[UUID]) = db.session:
    val s      = Session.current
    val makers = Seq("Acme", "Globex").map { n => val m = Manufacturer(); m.name.set(n); s.save(m); m }
    val products = (1 to 10).map { i =>
      val p = Product(); p.name.set(s"product $i"); p.price.set(BigDecimal(i) + BigDecimal("0.99"))
      p.manufacturer.set(Ref.of(makers(i % 2))); s.save(p); p
    }
    val customer = Customer(); customer.name.set("Ada"); s.save(customer)
    val ids = (1 to orders).map { o =>
      val order = Order()
      order.customer.set(Ref.of(customer))
      for i <- 0 until lines do
        val l = OrderLine(); l.product.set(Ref.of(products((o + i) % products.size))); l.quantity.set(i + 1)
        order.lines.add(l)
      s.save(order)
      order.id.get
    }
    (ids, products.map(_.id.get))

  test("the mapping: columns from the types, the snapshot slot is not a property"):
    val m = db.mappingOf(Reflection.of[Order])
    assertEquals(m.table, "orders")
    assertEquals(m.columns.map(_.column), Vector("id", "version", "status", "customer_id", "note", "created_at"))
    assertEquals(m.collections.map(c => s"${c.name} -> ${c.element.table} by ${c.ownerColumn}"), Vector("lines -> order_line by order_id"))
    assertEquals(m.generated.map(_.column), Vector("created_at"))
    assert(m.model.property("ormSnapshot").isEmpty)

  test("insert a new aggregate: one statement, version 0, the database's values read back"):
    db.session:
      val s     = Session.current
      val (ids, _) = fixture(1, 0)
      val order = Order()
      val line  = OrderLine()
      line.product.set(Ref(sql("select id::text from product limit 1").head.nn.pipe(UUID.fromString)))
      order.lines.add(line)
      order.note.set(Some("first"))
      val before = s.statementCount
      assert(s.save(order))
      assertEquals(s.statementCount - before, 1)
      assertEquals(order.version.get, 0L)
      assert(order.createdAt.get.isAfter(java.time.Instant.EPOCH))
      assertEquals(sql("select count(*)::text from order_line where order_id = $1::uuid", order.id.get.toString).head, "1")

  test("load on access: the root alone, the collection on first access, nothing on the second"):
    val (ids, _) = fixture(1, 3)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids.head)
      assertEquals(s.statementCount, 1)
      assertEquals(order.lines.size, 0) // unloaded: the stand-in leaves the holder empty until access (XR-O2)
      import s.loaded
      assertEquals(order.lines.loaded.size, 3)
      assertEquals(s.statementCount, 2)
      assertEquals(order.lines.loaded.snapshot.map(_.quantity.get).toList, List(1, 2, 3))
      assertEquals(s.statementCount, 2)
      assert(s.get[Order](ids.head) eq order, "one instance per id")
      assertEquals(s.statementCount, 2)

  test("@BatchSize(16): one statement loads the lines of up to 16 orders of the session"):
    val (ids, _) = fixture(20, 2)
    db.session:
      val s      = Session.current
      import s.loaded
      val orders = ids.map(id => s.get[Order](id))
      val start  = s.statementCount
      assertEquals(orders.head.lines.loaded.size, 2)
      assertEquals(s.statementCount - start, 1)
      for o <- orders.take(16) do assertEquals(o.lines.loaded.size, 2)
      assertEquals(s.statementCount - start, 1)
      for o <- orders do assertEquals(o.lines.loaded.size, 2)
      assertEquals(s.statementCount - start, 2)

  test("Ref.get loads on access with the target class's @BatchSize(8)"):
    val (ids, _) = fixture(1, 10)
    db.session:
      val s     = Session.current
      import s.loaded
      val order = s.get[Order](ids.head)
      val lines = order.lines.loaded
      val start = s.statementCount
      val names = lines.snapshot.map(_.product.get.get.name.get)
      assertEquals(names.size, 10)
      assertEquals(s.statementCount - start, 2, "10 distinct products in chunks of 8")
      val makers = lines.snapshot.map(_.product.get.get.manufacturer.get.get.name.get).toSet
      assertEquals(makers, Set("Acme", "Globex"))
      assertEquals(s.statementCount - start, 3, "two manufacturers in one chunk")
      assert(lines(0).product.get.get eq lines(0).product.get.get)

  test("save: the diff in one statement; a second save writes nothing"):
    val (ids, products) = fixture(1, 3)
    db.session:
      val s     = Session.current
      import s.loaded
      val order = s.get[Order](ids.head)
      val lines = order.lines.loaded
      order.status.set(OrderStatus.Paid)
      lines(1).quantity.set(20)
      lines.removeAt(0)                     // delete position 0, move 1 -> 0, 2 -> 1
      val l = OrderLine(); l.product.set(Ref(products.head)); l.quantity.set(40)
      lines.add(l)                          // insert position 2
      val before = s.statementCount
      assert(s.save(order))
      assertEquals(s.statementCount - before, 1)
      assertEquals(order.version.get, 1L)
      assert(!s.save(order))
      assertEquals(s.statementCount - before, 1)
    db.session:
      val s     = Session.current
      import s.loaded
      val order = s.get[Order](ids.head)
      assertEquals(order.status.get, OrderStatus.Paid)
      assertEquals(order.version.get, 1L)
      assertEquals(order.lines.loaded.snapshot.map(_.quantity.get).toList, List(20, 3, 40))

  test("an unloaded collection is not part of the diff; a write to it is refused"):
    val (ids, _) = fixture(1, 2)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids.head)
      order.note.set(Some("only the root"))
      assert(s.save(order))
      assertEquals(sql("select count(*)::text from order_line where order_id = $1::uuid", ids.head.toString).head, "2")
      order.lines.add(OrderLine())          // without loading: the stand-in notices it
      intercept[NotLoaded](s.save(order))

  test("stale version: the second writer gets StaleAggregate and writes nothing"):
    val (ids, _) = fixture(1, 1)
    val a = db.openSession(); val b = db.openSession()
    val oa = a.get[Order](ids.head); val ob = b.get[Order](ids.head)
    oa.note.set(Some("a")); ob.note.set(Some("b"))
    a.save(oa)
    intercept[StaleAggregate](b.save(ob))
    assertEquals(sql("select note from orders where id = $1::uuid", ids.head.toString).head, "a")
    a.close(); b.close()

  test("StaleAggregate between load steps: the root changed before the collection loaded"):
    val (ids, _) = fixture(1, 1)
    db.session:
      val s     = Session.current
      import s.loaded
      val order = s.get[Order](ids.head)
      sql("update orders set version = version + 1 where id = $1::uuid", ids.head.toString)
      intercept[StaleAggregate](order.lines.loaded)

  test("the assertion (5.4): children changed without the root make the save fail as AggregateDamaged, undone"):
    val (ids, _) = fixture(1, 2)
    db.session:
      val s     = Session.current
      import s.loaded
      val order = s.get[Order](ids.head)
      val lines = order.lines.loaded
      // another writer deletes a line without touching the root (what the version cannot see)
      sql("delete from order_line where id = $1::uuid", lines(0).id.get.toString)
      lines.removeAt(0)
      order.status.set(OrderStatus.Cancelled)
      val e = intercept[AggregateDamaged](s.save(order))
      assert(e.getCause.getMessage.contains("null value not allowed"), e.getCause.getMessage)
      assertEquals(version("orders", ids.head), 0L)
      assertEquals(sql("select status from orders where id = $1::uuid", ids.head.toString).head, "Open")

  test("NotLoaded after close; LoadInBatch inside Property.batch"):
    val (ids, _) = fixture(1, 1)
    val s     = db.openSession()
    val order = s.get[Order](ids.head)
    import s.loaded
    intercept[LoadInBatch](Property.batch(order.lines.loaded.size))
    s.close()
    intercept[NotLoaded](order.lines.loaded)
    intercept[NotLoaded](order.customer.get.get)

  test("delete: the guard; a referenced root is StillReferenced"):
    val (ids, products) = fixture(1, 1)
    db.session:
      val s = Session.current
      val order = s.get[Order](ids.head)
      s.delete(order)
      assert(sql("select id from orders where id = $1::uuid", ids.head.toString).isEmpty)
      assertEquals(sql("select count(*)::text from order_line where order_id = $1::uuid", ids.head.toString).head, "0")
    val (_, more) = fixture(1, 1)
    db.session:
      val s = Session.current
      val used = sql("select product_id::text from order_line limit 1").head.nn.pipe(UUID.fromString)
      intercept[StillReferenced](s.delete(s.get[Product](used)))

  test("transaction: a locking load, rollback puts snapshot and version back"):
    val (ids, _) = fixture(1, 1)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids.head)
      intercept[IllegalStateException]:
        s.transaction:
          val locked = s.get[Order](ids.head, lock = true)
          assert(locked eq order)
          order.note.set(Some("rolled back"))
          s.save(order)
          assertEquals(order.version.get, 1L)
          throw new IllegalStateException("abort")
      assertEquals(order.version.get, 0L)
      assertEquals(version("orders", ids.head), 0L)
      s.transaction(s.save(order))
      assertEquals(version("orders", ids.head), 1L)

  extension [A](a: A) private def pipe[B](f: A => B): B = f(a)
