package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.property.Property
import com.anjunar.scalaee.reflection.Reflection

/** AP0 on PostgreSQL 19 (docs/ap0/report.md): the Order slice through pgJDBC on the JVM, and phase 1's first items. */
class Ap0Suite extends LabSuite:

  test("the mapping: columns from the types, the snapshot slot is not a property"):
    val m = db.mappingOf(Reflection.of[Order])
    assertEquals(m.table, "orders")
    assertEquals(m.columns.map(_.column), Vector("id", "version", "status", "customer_id", "note", "created_at"))
    assertEquals(m.tree.map(c => s"${c.path} -> ${c.element.table} by ${c.ownerColumn} as ${c.holding}"), Vector(
      "Order.lines -> order_line by order_id as List", "OrderLine.discounts -> discount by order_line_id as Set",
      "Order.shipment -> shipment by order_id as One", "Shipment.parcels -> parcel by shipment_id as List"))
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
      assert(!order.lines.isLoaded, "not loaded (Property 7.9); isLoaded does not load")
      assertEquals(s.statementCount, 1)
      assertEquals(order.lines.size, 3)
      assertEquals(s.statementCount, 2)
      assertEquals(order.lines.snapshot.map(_.quantity.get).toList, List(1, 2, 3))
      assertEquals(s.statementCount, 2)
      assert(s.get[Order](ids.head) eq order, "one instance per id")
      assertEquals(s.statementCount, 2)

  test("@BatchSize(16): one statement loads the lines of up to 16 orders of the session"):
    val (ids, _) = fixture(20, 2)
    db.session:
      val s      = Session.current
      val orders = ids.map(id => s.get[Order](id))
      val start  = s.statementCount
      assertEquals(orders.head.lines.size, 2)
      assertEquals(s.statementCount - start, 1)
      for o <- orders.take(16) do assertEquals(o.lines.size, 2)
      assertEquals(s.statementCount - start, 1)
      for o <- orders do assertEquals(o.lines.size, 2)
      assertEquals(s.statementCount - start, 2)

  test("Ref.get loads on access with the target class's @BatchSize(8)"):
    val (ids, _) = fixture(1, 10)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids.head)
      val lines = order.lines
      lines.load()                      // the explicit load (Property 7.9); a read would do the same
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
      val order = s.get[Order](ids.head)
      val lines = order.lines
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
      val order = s.get[Order](ids.head)
      assertEquals(order.status.get, OrderStatus.Paid)
      assertEquals(order.version.get, 1L)
      assertEquals(order.lines.snapshot.map(_.quantity.get).toList, List(20, 3, 40))

  test("an unloaded collection is not part of the diff; a write to it loads it first"):
    val (ids, _) = fixture(1, 2)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids.head)
      order.note.set(Some("only the root"))
      assert(s.save(order))
      assertEquals(sql("select count(*)::text from order_line where order_id = $1::uuid", ids.head.toString).head, "2")
      val before = s.statementCount
      order.lines.add(OrderLine())          // the write loads the two lines first (Property 7.9)
      assertEquals(s.statementCount, before + 1)
      assertEquals(order.lines.size, 3)
      assert(s.save(order))
      assertEquals(sql("select count(*)::text from order_line where order_id = $1::uuid", ids.head.toString).head, "3")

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
      val order = s.get[Order](ids.head)
      sql("update orders set version = version + 1 where id = $1::uuid", ids.head.toString)
      intercept[StaleAggregate](order.lines.size)

  test("the assertion (5.4): children changed without the root make the save fail as AggregateDamaged, undone"):
    val (ids, _) = fixture(1, 2)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids.head)
      val lines = order.lines
      // another writer deletes a line without touching the root (what the version cannot see)
      sql("delete from order_line where id = $1::uuid", lines(0).id.get.toString)
      lines.removeAt(0)
      order.status.set(OrderStatus.Cancelled)
      val e = intercept[AggregateDamaged](s.save(order))
      assertEquals(e.getCause.asInstanceOf[com.anjunar.scalaee.orm.spi.SqlFailure].sqlState, "22004")
      assertEquals(version("orders", ids.head), 0L)
      assertEquals(sql("select status from orders where id = $1::uuid", ids.head.toString).head, "Open")

  test("NotLoaded after close; LoadInBatch inside Property.batch"):
    val (ids, _) = fixture(1, 1)
    val s     = db.openSession()
    val order = s.get[Order](ids.head)
    intercept[LoadInBatch](Property.batch(order.lines.size))
    s.close()
    intercept[NotLoaded](order.lines.size)
    intercept[NotLoaded](order.customer.get.get)

  test("XR-O2: a listener that reads during the refresh delivery gets LoadInBatch; the next access loads"):
    val (ids, _) = fixture(1, 2)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids.head)
      assertEquals(order.lines.size, 2)
      var refused = 0
      var heard   = 0
      val sub = order.lines.onChange { _ =>
        heard += 1
        try order.lines.size
        catch case _: LoadInBatch => refused += 1
      }
      s.refresh(order)                       // clear and unload in one batch; the removal is delivered after both
      assertEquals((heard, refused), (1, 1))
      assert(!order.lines.isLoaded, "the refused load left it not loaded")
      val before = s.statementCount
      assertEquals(order.lines.size, 2)      // outside the delivery the access loads
      assertEquals(s.statementCount, before + 1)
      assertEquals(heard, 2, "the fill of an observed collection is delivered")
      sub.close()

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

  // ---- phase 1 (docs/phase1/report.md) -------------------------------------------------------------------------------

  test("saveAll: three new orders in one statement, three changed ones in another"):
    val (ids, products) = fixture(0, 0)
    db.session:
      val s      = Session.current
      val orders = (1 to 3).map { i =>
        val o = Order(); val l = OrderLine(); l.product.set(Ref(products(i))); l.quantity.set(i); o.lines.add(l); o
      }
      val before = s.statementCount
      assertEquals(s.saveAll(orders), 3)
      assertEquals(s.statementCount - before, 1)
      assert(orders.forall(_.version.get == 0L))
      assert(orders.forall(_.createdAt.get.isAfter(java.time.Instant.EPOCH)))
      for (o, i) <- orders.zipWithIndex do
        o.note.set(Some(s"n$i"))
        o.lines(0).quantity.set(10 + i)
      assertEquals(s.saveAll(orders), 3)
      assertEquals(s.statementCount - before, 2)
      assert(orders.forall(_.version.get == 1L))
      assertEquals(s.saveAll(orders), 0)
      assertEquals(s.statementCount - before, 2)
    val q = sql("select string_agg(l.quantity::text, ',' order by l.quantity) from order_line l join orders o on o.id = l.order_id where o.note like 'n%'")
    assertEquals(q.head, "10,11,12")

  test("saveAll is all or nothing: one stale root, StaleAggregate names it, nothing written"):
    val (ids, _) = fixture(3, 1)
    db.session:
      val s      = Session.current
      val orders = ids.map(id => s.get[Order](id))
      sql("update orders set version = version + 1 where id = $1::uuid", ids(1).toString)
      orders.foreach(_.note.set(Some("batch")))
      val e = intercept[StaleAggregate](s.saveAll(orders))
      assert(e.getMessage.contains(ids(1).toString), e.getMessage)
      assertEquals(sql("select count(*)::text from orders where note = 'batch'").head, "0")
      assertEquals(version("orders", ids(0)), 0L)

  test("values: a set as text[], a map as jsonb, a list as text[]; masked updates touch only what changed"):
    db.session:
      val s = Session.current
      val p = Product(); p.name.set("tagged"); p.tags.setAll(Seq("b", "a")); p.attributes.setAll(Seq("colour" -> "red", "size" -> "L"))
      s.save(p)
      val c = Customer(); c.name.set("Bob"); c.phones.setAll(Seq("+49 1", "+49 2")); s.save(c)
      assertEquals(sql("select tags::text from product where id = $1::uuid", p.id.get.toString).head, "{a,b}")
      assertEquals(sql("select attributes->>'colour' from product where id = $1::uuid", p.id.get.toString).head, "red")
      sql("update product set name = 'renamed elsewhere' where id = $1::uuid", p.id.get.toString) // a column outside the mask
      p.tags.add("c")
      // the version guard would refuse a stale save; the name write above did not bump the version, so the mask shows
      assert(s.save(p))
      assertEquals(sql("select name || ' ' || tags::text from product where id = $1::uuid", p.id.get.toString).head, "renamed elsewhere {a,b,c}")
    db.session:
      val s = Session.current
      val p = s.find[Product](UUID.fromString(sql("select id::text from product where tags @> '{c}'").head.nn)).get
      assertEquals(p.tags.snapshot.toSet, Set("a", "b", "c"))
      assertEquals(p.attributes.snapshot.toMap, Map("colour" -> "red", "size" -> "L"))
      val c = s.find[Customer](UUID.fromString(sql("select id::text from customer where name = 'Bob'").head.nn)).get
      assertEquals(c.phones.snapshot.toList, List("+49 1", "+49 2"))
      c.phones.removeAt(0)
      assert(s.save(c))
      assert(!s.save(c))

  test("refresh: the database's state overwrites the instance; collections unloaded again"):
    val (ids, _) = fixture(1, 2)
    db.session:
      val s     = Session.current
      val order = s.get[Order](ids.head)
      assertEquals(order.lines.size, 2)
      order.note.set(Some("local"))
      sql("update orders set note = 'theirs', version = version + 1 where id = $1::uuid", ids.head.toString)
      sql("delete from order_line where order_id = $1::uuid and position = 1", ids.head.toString)
      assert(s.refresh(order) eq order)
      assertEquals(order.note.get, Some("theirs"))
      assertEquals(order.version.get, 1L)
      assert(!order.lines.isLoaded, "not loaded again")
      assertEquals(order.lines.size, 1)
      order.note.set(Some("mine"))
      assert(s.save(order))
      assertEquals(version("orders", ids.head), 2L)

  test("retrying: a stale attempt runs the block again from the database's state"):
    val (ids, _) = fixture(1, 1)
    var attempts = 0
    db.session:
      val s = Session.current
      s.retrying(3):
        attempts += 1
        val order = s.get[Order](ids.head)
        if attempts == 1 then sql("update orders set version = version + 1 where id = $1::uuid", ids.head.toString)
        order.note.set(Some(s"attempt $attempts"))
        s.save(order)
    assertEquals(attempts, 2)
    assertEquals(sql("select note from orders where id = $1::uuid", ids.head.toString).head, "attempt 2")
    intercept[StaleAggregate]:
      db.session:
        val s = Session.current
        s.retrying(2):
          val order = s.get[Order](ids.head)
          sql("update orders set version = version + 1 where id = $1::uuid", ids.head.toString)
          order.note.set(Some("never"))
          s.save(order)

  extension [A](a: A) private def pipe[B](f: A => B): B = f(a)
