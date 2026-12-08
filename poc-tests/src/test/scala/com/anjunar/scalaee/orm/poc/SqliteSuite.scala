package com.anjunar.scalaee.orm.poc

import java.util.UUID

import scala.util.chaining.*

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.property.Property
import com.anjunar.scalaee.reflection.Reflection

/** SQLite beside PostgreSQL (Q-O16, 14.4) on the JVM: the Order slice through sqlite-jdbc, G1's cases (the save's
  * semantics: the diff, stale, `AggregateDamaged`, a child of another aggregate, `StillReferenced`, `saveAll` all or
  * nothing, transactions) and G4's query shapes. A database file of its own under `target/`; no server.
  */
class SqliteSuite extends munit.FunSuite:
  private var source: SqliteJdbcSource = null
  private var db: Database             = null

  override def beforeAll(): Unit =
    val dir = java.nio.file.Paths.get("target", "sqlite")
    java.nio.file.Files.createDirectories(dir)
    val file = dir.resolve("orm_g1.db")
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    source = SqliteJdbcSource.file(file)
    db = new Database(source, dialect = Sqlite.dialect)
    db.recreateSchema(Reflection.of[Manufacturer], Reflection.of[Product], Reflection.of[Customer], Reflection.of[Order])

  override def afterAll(): Unit = source.close()

  /** One raw statement, as another writer would send it. */
  private def sql(text: String, params: String*): Vector[String | Null] =
    val c = source.lease()
    try c.query(text, params) finally c.release(false)

  private def version(table: String, id: UUID): Long = sql(s"select version from $table where id = ?1", id.toString).head.nn.toLong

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

  test("the dialect and the schema: STRICT tables, foreign keys on"):
    assertEquals(db.dialect.name, "sqlite")
    assert(sql("select sql from sqlite_schema where name = 'orders'").head.nn.toLowerCase.contains("strict"))
    assertEquals(sql("pragma foreign_keys").head, "1")

  test("insert a new aggregate: version 0, the generated instant read back, all levels written"):
    val (_, products) = fixture(0, 0)
    db.session:
      val s     = Session.current
      val order = Order()
      val line  = OrderLine(); line.product.set(Ref(products.head)); line.quantity.set(3)
      val d = Discount(); d.code.set("X"); d.percent.set(5); line.discounts.add(d)
      order.lines.add(line)
      val sh = Shipment(); sh.carrier.set("DHL"); val p = Parcel(); p.weight.set(BigDecimal("1.250")); sh.parcels.add(p)
      order.shipment.set(Some(sh))
      order.note.set(Some("first"))
      assert(s.save(order))
      assertEquals(order.version.get, 0L)
      assert(order.createdAt.get.isAfter(java.time.Instant.now().minusSeconds(60)))
      assertEquals(sql("select count(*) from discount").head, "1")
      assertEquals(sql("select weight from parcel").head, "1.250")
      val id = order.id.get
    db.session:
      val s = Session.current
      val o = s.query[Order].where(o => o.note.isDefined).list.head
      assertEquals(o.lines(0).discounts.snapshot.map(_.code.get).toSet, Set("X"))
      assertEquals(o.shipment.get.get.parcels(0).weight.get, BigDecimal("1.250"))
      assertEquals(o.status.get, OrderStatus.Open)

  test("load on access, @BatchSize, Ref.get"):
    val (ids, _) = fixture(20, 2)
    db.session:
      val s      = Session.current
      val orders = ids.map(id => s.get[Order](id))
      val start  = s.statementCount
      assertEquals(orders.head.lines.size, 2)
      for o <- orders.take(16) do assertEquals(o.lines.size, 2)
      assertEquals(s.statementCount - start, 1)
      assertEquals(orders.head.lines.snapshot.map(_.quantity.get).toList, List(1, 2))
      assertEquals(orders.head.customer.get.get.name.get, "Ada")
      assert(orders.head.lines(0).product.get.get.manufacturer.get.get.name.get.nonEmpty)

  test("save: the diff as steps; a second save writes nothing"):
    val (ids, products) = fixture(1, 3)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids.head)
      val lines = order.lines
      order.status.set(OrderStatus.Paid)
      lines(1).quantity.set(20)
      lines.removeAt(0)
      val l = OrderLine(); l.product.set(Ref(products.head)); l.quantity.set(40)
      lines.add(l)
      assert(s.save(order))
      assertEquals(order.version.get, 1L)
      val before = s.statementCount
      assert(!s.save(order))
      assertEquals(s.statementCount, before)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids.head)
      assertEquals(order.status.get, OrderStatus.Paid)
      assertEquals(order.lines.snapshot.map(_.quantity.get).toList, List(20, 3, 40))

  test("a reorder of a list: positions swap in one save"):
    val (ids, _) = fixture(1, 3)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids.head)
      val last  = order.lines(2)
      order.lines.removeAt(2)
      order.lines.insert(0, last)
      assert(s.save(order))
    db.session:
      assertEquals(Session.current.get[Order](ids.head).lines.snapshot.map(_.quantity.get).toList, List(3, 1, 2))

  test("values: a set and a map as JSON text, masked updates"):
    db.session:
      val s = Session.current
      val p = Product(); p.name.set("tagged"); p.tags.setAll(Seq("b", "a")); p.attributes.setAll(Seq("colour" -> "red"))
      s.save(p)
      p.attributes.put("size", "L")
      assert(s.save(p))
      val id = p.id.get
      assertEquals(sql("select tags from product where id = ?1", id.toString).head, """["a","b"]""")
    db.session:
      val s = Session.current
      val p = s.query[Product].where(p => p.name === "tagged").list.head
      assertEquals(p.tags.snapshot.toSet, Set("a", "b"))
      assertEquals(p.attributes.snapshot.toMap, Map("colour" -> "red", "size" -> "L"))

  test("stale version: the second writer gets StaleAggregate and writes nothing"):
    val (ids, _) = fixture(1, 1)
    val a = db.openSession(); val b = db.openSession()
    val oa = a.get[Order](ids.head); val ob = b.get[Order](ids.head)
    oa.note.set(Some("a")); ob.note.set(Some("b"))
    a.save(oa)
    intercept[StaleAggregate](b.save(ob))
    assertEquals(sql("select note from orders where id = ?1", ids.head.toString).head, "a")
    a.close(); b.close()

  test("the client-side assertion (5.4, 14.4): a line deleted behind the root's back is AggregateDamaged, undone"):
    val (ids, _) = fixture(1, 2)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids.head)
      val lines = order.lines
      sql("delete from order_line where id = ?1", lines(0).id.get.toString)
      lines.removeAt(0)
      order.status.set(OrderStatus.Cancelled)
      intercept[AggregateDamaged](s.save(order))
      assertEquals(version("orders", ids.head), 0L)
      assertEquals(sql("select status from orders where id = ?1", ids.head.toString).head, "Open")

  test("a child of another aggregate: an update of a line moved to another order touches nothing, undone"):
    val (ids, _) = fixture(2, 1)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids(0))
      val line  = order.lines(0)
      sql("update order_line set order_id = ?1 where id = ?2", ids(1).toString, line.id.get.toString)
      line.quantity.set(99)
      intercept[AggregateDamaged](s.save(order))
      assertEquals(sql("select quantity from order_line where id = ?1", line.id.get.toString).head, "1")
      assertEquals(version("orders", ids(0)), 0L)

  test("saveAll: all or nothing; one stale root is named"):
    val (ids, _) = fixture(3, 1)
    db.session:
      val s      = Session.current
      val orders = ids.map(id => s.get[Order](id))
      sql("update orders set version = version + 1 where id = ?1", ids(1).toString)
      orders.foreach(_.note.set(Some("batch")))
      val e = intercept[StaleAggregate](s.saveAll(orders))
      assert(e.getMessage.contains(ids(1).toString), e.getMessage)
      assertEquals(sql("select count(*) from orders where note = 'batch'").head, "0")
      assertEquals(version("orders", ids(0)), 0L)

  test("delete: the guard, the cascade; a referenced root is StillReferenced"):
    val (ids, _) = fixture(1, 1)
    db.session:
      val s = Session.current
      s.delete(s.get[Order](ids.head))
      assertEquals(sql("select count(*) from order_line where order_id = ?1", ids.head.toString).head, "0")
    fixture(1, 1)
    db.session:
      val s    = Session.current
      val used = sql("select product_id from order_line limit 1").head.nn.pipe(UUID.fromString)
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
          throw new IllegalStateException("abort")
      assertEquals(order.version.get, 0L)
      assertEquals(version("orders", ids.head), 0L)
      s.transaction(s.save(order))
      assertEquals(version("orders", ids.head), 1L)

  test("G4 on SQLite: where, like, isIn, order, limit, count, keyset page, projection, bulk update and delete, rows"):
    fixture(0, 0)
    db.session:
      val s = Session.current
      val q = s.query[Product].where(p => p.price > BigDecimal("5")).orderBy(p => p.price.desc)
      val prices = q.list.map(_.price.get)
      assert(prices.nonEmpty && prices == prices.sortBy(-_), prices.toString)
      assert(s.query[Product].where(p => p.name.like("product 1%")).count >= 2)
      assertEquals(s.query[Product].where(p => p.name.like("PRODUCT 1")).count, 0L)
      assert(s.query[Product].where(p => p.name.ilike("PRODUCT 1")).count >= 1)
      assert(s.query[Manufacturer].where(m => m.name.isIn(Seq("Acme", "Globex"))).count >= 2)
      val viaRef = s.query[Product].where(p => p.manufacturer.get.get.name === "Acme").count
      assert(viaRef >= 5, viaRef.toString)
      val first = s.query[Product].orderBy(p => p.name.asc).page(3)
      val next  = s.query[Product].orderBy(p => p.name.asc).page(3, first.next)
      assertEquals(first.items.size, 3)
      assert(next.items.head.name.get >= first.items.last.name.get && !first.items.exists(_ eq next.items.head))
      val names = s.query[Product].where(p => p.price < BigDecimal("3") && p.price > BigDecimal("0")).select(p => p.name.col).list
      assert(names.forall(_.startsWith("product")), names.toString)
      val n = s.update[Product].set(p => p.name := "cheap").where(p => p.price < BigDecimal("2")).execute()
      assert(n >= 1)
      assertEquals(s.rows(sql"select count(*) as n from product where name = ${"cheap"}").head.render, s"""{"n":$n}""")
      val gone = s.deleteWhere[Customer](c => c.name === "nobody")
      assertEquals(gone, 0)
