package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*

/** Phase 2 (docs/phase2/report.md): the query language of 7 on PostgreSQL 19, the cases of G4 that concern queries. */
class Phase2Suite extends LabSuite:

  /** A customer named `who` with `n` orders: order i has status Paid when i is even, i + 1 lines of quantity 1 to
    * i + 1 (line k with k + 1 discounts of 5 % each), a note on every third, a shipment by DHL or UPS.
    */
  private def world(who: String, n: Int): (Customer, Vector[UUID]) = db.session:
    val s = Session.current
    val m = Manufacturer(); m.name.set(s"$who maker"); s.save(m)
    val products = (0 until 3).map { i =>
      val p = Product(); p.name.set(s"$who product $i"); p.price.set(BigDecimal(i + 1)); p.manufacturer.set(Ref.of(m)); s.save(p); p
    }
    val c = Customer(); c.name.set(who); c.address.city.set(s"$who city"); s.save(c)
    val ids = (0 until n).map { i =>
      val o = Order()
      o.customer.set(Ref.of(c))
      if i % 2 == 0 then o.status.set(OrderStatus.Paid)
      if i % 3 == 0 then o.note.set(Some(s"note $i"))
      for k <- 0 to i % 4 do
        val l = OrderLine(); l.product.set(Ref.of(products(k % 3))); l.quantity.set(k + 1)
        for d <- 0 to k do { val x = Discount(); x.code.set(s"D$d"); x.percent.set(5 * (d + 1)); l.discounts.add(x) }
        o.lines.add(l)
      val sh = Shipment(); sh.carrier.set(if i % 2 == 0 then "DHL" else "UPS"); o.shipment.set(Some(sh))
      s.save(o)
      o.id.get
    }.toVector
    (c, ids)

  test("where and orderBy: one statement, roots in the identity map, collections unloaded"):
    val (c, ids) = world("Q1", 6)
    db.session:
      val s = Session.current
      val q = s.query[Order].where(o => o.customer.is(c)).where(o => o.status === OrderStatus.Paid).orderBy(o => o.createdAt.asc)
      val paid = q.list
      assertEquals(s.statementCount, 1)
      assertEquals(paid.map(_.id.get).toSet, Set(ids(0), ids(2), ids(4)))
      assert(s.get[Order](ids(0)) eq paid.find(_.id.get == ids(0)).get)
      assertEquals(s.statementCount, 1, "get answered from the identity map")
      assert(!paid.head.lines.isLoaded, "collections load on access")
      assertEquals(q.count, 3L)
      assert(q.exists)
      assertEquals(s.query[Order].where(o => o.customer.is(c)).where(o => o.status === OrderStatus.Cancelled).option, None)
      // late rows (P2-F1): with a limit the owned to-one subqueries run for the kept roots only
      val late = q.limit(2).compiled.sql
      assert(late.contains("as __k0") && late.indexOf("\"shipment\"") < late.indexOf("from (select r.*"), late)
      assertEquals(q.limit(2).list.map(_.id.get), paid.take(2).map(_.id.get))

  test("navigation: a reference's get is a left join, reused for the same route"):
    val (_, ids) = world("Q2", 4)
    db.session:
      val s = Session.current
      val q = s.query[Order]
        .where(o => o.customer.get.get.name === "Q2")
        .where(o => o.customer.get.get.address.city === "Q2 city")
        .orderBy(o => o.customer.get.get.name.asc)
      assertEquals(q.list.map(_.id.get).toSet, ids.toSet)
      val sql = q.compiled.sql
      assertEquals("left join".r.findAllIn(sql).size, 1, sql)
      assert(sql.contains("\"address_city\""), sql)

  test("Option, the owned to-one entity, isIn, like and the boolean operators"):
    val (c, ids) = world("Q3", 6)
    db.session:
      val s    = Session.current
      val mine = s.query[Order].where(o => o.customer.is(c))
      assertEquals(mine.where(o => o.note.isDefined).list.map(_.id.get).toSet, Set(ids(0), ids(3)))
      assertEquals(mine.where(o => o.shipment.get.get.carrier === "UPS").count, 3L)
      assertEquals(mine.where(o => o.status.isIn(Seq(OrderStatus.Paid, OrderStatus.Cancelled))).count, 3L)
      assertEquals(mine.where(o => (o.note like "note %") && !(o.status === OrderStatus.Paid)).list.map(_.id.get), Vector(ids(3)))
      assertEquals(mine.where(o => o.note.isEmpty || o.status === OrderStatus.Open).count, 5L)

  test("exists over owned collections, two levels deep and through a reference"):
    val (c, ids) = world("Q4", 8)
    db.session:
      val s    = Session.current
      val mine = s.query[Order].where(o => o.customer.is(c))
      // order i has i % 4 + 1 lines with quantities 1 to i % 4 + 1
      assertEquals(mine.where(o => exists(o.lines.each.quantity >= 3)).list.map(_.id.get).toSet, Set(ids(2), ids(3), ids(6), ids(7)))
      // line k has k + 1 discounts of 5 % to 5 (k + 1) %
      assertEquals(mine.where(o => exists(o.lines.each.discounts.each.percent === 20)).list.map(_.id.get).toSet, Set(ids(3), ids(7)))
      assertEquals(mine.where(o => exists(o.lines.each.product.get.get.name === "Q4 product 2")).count, 4L)
      // both conditions on the same line
      assertEquals(mine.where(o => exists(o.lines.each.quantity === 2 && o.lines.each.product.get.get.name === "Q4 product 1")).count, 6L)

  test("a collection outside exists, and ill-typed or misused paths, are refused"):
    db.session:
      val s = Session.current
      intercept[MappingException](s.query[Order].where(o => o.lines.each.quantity > 1).list)
      intercept[MappingException](s.query[Order].where(o => exists(o.status === OrderStatus.Open)).list)
    assert(compileErrors("""db.session(Session.current.query[Order].where(o => o.status === 5))""").nonEmpty)
    // A value read from the entity parameter (`o.note === o.note.get`) fails at `@compileTimeOnly`, after the type
    // checker, so compileErrors cannot see it; Property tests it by running the compiler (CaptureCompileSuite, 23.3).
    assert(compileErrors("""db.session(Session.current.query[Order].where(o => o.customer.get.get.name === 3))""").nonEmpty)

  test("projections: tuples, grouping, aggregates, a single column"):
    val (c, _) = world("Q5", 6)
    db.session:
      val s    = Session.current
      val mine = s.query[Order].where(o => o.customer.is(c))
      val byStatus = mine.select(o => tuple(o.status.col, count)).groupBy(o => o.status.col).orderBy(o => o.status.asc).list
      assertEquals(byStatus, Vector((OrderStatus.Open, 3L), (OrderStatus.Paid, 3L)))
      assertEquals(mine.select(o => o.customer.get.get.name.col).limit(1).list, Vector("Q5"))
      val carriers = mine.select(o => tuple(o.shipment.get.get.carrier.col, countDistinct(o.id.col))).groupBy(o => o.shipment.get.get.carrier.col)
        .orderBy(o => o.shipment.get.get.carrier.asc).list
      assertEquals(carriers, Vector(("DHL", 3L), ("UPS", 3L)))
      assertEquals(mine.select(o => tuple(min(o.createdAt.col), max(o.createdAt.col))).list.size, 1)

  test("explicit joins: along a reference, on any condition, a self-join; projections over both"):
    val (c, ids) = world("Q8", 4)
    db.session:
      val s     = Session.current
      val pairs = s.query[Order].join(o => o.customer).where((o, x) => x.name === "Q8").orderBy((o, _) => o.createdAt.asc).list
      assertEquals(s.statementCount, 1)
      assertEquals(pairs.map(_._1.id.get), ids)
      assert(pairs.forall(_._2 eq pairs.head._2), "one customer instance in the identity map")
      assertEquals(pairs.head._2.name.get, "Q8")
      val sql = s.query[Order].join(o => o.customer).compiled.sql
      assert(sql.contains("cross join") && !sql.contains("left join"), sql)
      // a self-join: orders of the same customer created later
      val later = s.query[Order].where(o => o.customer.is(c))
        .joinWhere[Order]((a, b) => a.customer.col === b.customer.col && a.createdAt.col < b.createdAt.col)
      assertEquals(later.count, 6L) // 4 orders: 3 + 2 + 1 pairs
      val names = s.query[Order].join(o => o.customer).where((o, x) => x.name === "Q8")
        .select((o, x) => tuple(x.name.col, count)).groupBy((_, x) => x.name.col).list
      assertEquals(names, Vector(("Q8", 4L)))

  test("sql fragments: arguments bound, never spliced, as condition, expression and statement"):
    val (c, ids) = world("Q9", 6)
    db.session:
      val s     = Session.current
      val mine  = s.query[Order].where(o => o.customer.is(c))
      val evil  = "x' or '1'='1"
      assertEquals(mine.where(_ => raw(sql"r.note = $evil")).count, 0L)
      assertEquals(mine.where(_ => raw(sql"r.note ~ ${"^note [0-3]$"}")).list.map(_.id.get).toSet, Set(ids(0), ids(3)))
      assertEquals(mine.select(_ => rawExpr[String](sql"upper(r.note)", "text")).orderBy(o => o.createdAt.asc).limit(1).list,
        Vector("NOTE 0"))
      val rows = s.rows(sql"select status, count(*) as n from orders where customer_id = ${c.id.get}::uuid group by status order by status")
      assertEquals(rows.size, 2)
      assertEquals(s.rows(sql"select ${evil}::text as t").head.render, """{"t":"x' or '1'='1"}""")

  test("G4: building and compiling queries constructs no entity and sends nothing; wrong joins and rows do not compile"):
    db.session:
      val s      = Session.current
      val before = Constructions.count.get
      val built = Vector(
        s.query[Order].where(o => o.customer.get.get.name === "x" && exists(o.lines.each.product.get.get.name like "p%"))
          .orderBy(o => o.createdAt.desc).limit(3).compiled,
        s.query[Order].join(o => o.customer).where((o, c) => c.address.city === "y").compiled,
        s.query[Order].joinWhere[Order]((a, b) => a.customer.col === b.customer.col).compiled,
        s.update[Order].set(o => o.note := None).where(o => o.status === OrderStatus.Open).compiled
      )
      assertEquals(Constructions.count.get, before, "no entity constructed, hence no getter of one called")
      assertEquals(s.statementCount, 0)
      assert(built.forall(_.sql.nonEmpty))
    assert(compileErrors("""db.session(Session.current.query[Order].join(o => o.status))""").nonEmpty, "join along a non-reference")
    assert(compileErrors("""db.session { val p: Projection[Order, String] = Session.current.query[Order].select(o => o.status.col) }""").nonEmpty,
      "a wrong projection type")
    assert(compileErrors("""db.session(Session.current.query[Order].where(o => o.nothing === 1))""").nonEmpty, "an unknown member")

  test("keyset paging: a total order, no row twice, none left out"):
    val (c, ids) = world("Q6", 25)
    db.session:
      val s     = Session.current
      val q     = s.query[Order].where(o => o.customer.is(c)).orderBy(o => o.status.desc).orderBy(o => o.createdAt.asc)
      val seen  = Vector.newBuilder[UUID]
      var after = Option.empty[String]
      var pages = 0
      while
        val p = q.page(10, after)
        seen ++= p.items.map(_.id.get)
        pages += 1
        after = p.next
        after.isDefined
      do ()
      val all = seen.result()
      assertEquals(pages, 3)
      assertEquals(all.size, 25)
      assertEquals(all.toSet, ids.toSet)
      assertEquals(all, q.list.map(_.id.get), "pages in the same order as the whole list")
      intercept[MappingException](s.query[Order].orderBy(o => o.note.asc).page(5))

  test("a cursor is the client's text: what no page gave is an IllegalArgumentException (the security review's OR-2)"):
    val (c, ids) = world("Q6b", 3)
    val id       = ids.head
    val bad = Seq(
      "", "{", "null", "\"x\"", "{\"a\":1}", "[]", "[\"NEW\"]", s"[\"2026-01-01T00:00:00Z\",\"$id\",1]", s"[null,\"$id\"]",
      s"[[\"2026-01-01T00:00:00Z\"],\"$id\"]", s"[{\"a\":1},\"$id\"]", s"[\"yesterday's\",\"$id\"]", s"[true,\"$id\"]",
      s"[\"294277-01-01T00:00:00Z\",\"$id\"]", "[\"2026-01-01T00:00:00Z\",\"1' or '1'='1\"]", "[\"2026-01-01T00:00:00Z\",7]"
    )
    for cursor <- bad do
      val e = intercept[IllegalArgumentException](db.session(Session.current.query[Order].where(o => o.customer.is(c)).orderBy(o => o.createdAt.asc).page(2, Some(cursor))))
      assert(e.getMessage.contains("cursor"), s"$cursor: ${e.getMessage}")
    db.session:
      val q = Session.current.query[Order].where(o => o.customer.is(c)).orderBy(o => o.createdAt.asc)
      assertEquals(q.page(2, q.page(2).next).items.size, 1)

  test("bulk update bumps the version: an instance loaded before is stale; bulk delete cascades"):
    val (c, ids) = world("Q7", 4)
    db.session:
      val s     = Session.current
      val early = s.get[Order](ids(0))
      val n = s.update[Order].set(o => o.note := Some("bulk")).set(o => o.status := OrderStatus.Cancelled)
        .where(o => o.customer.is(c)).where(o => o.status === OrderStatus.Paid).execute()
      assertEquals(n, 2)
      assertEquals(version("orders", ids(0)), 1L)
      early.note.set(Some("mine"))
      intercept[StaleAggregate](s.save(early))
    db.session:
      val s = Session.current
      assertEquals(s.query[Order].where(o => o.note === Some("bulk")).count, 2L)
      assertEquals(s.deleteWhere[Order](o => o.customer.is(c) && o.status === OrderStatus.Cancelled), 2)
      assertEquals(sql("select count(*)::text from shipment s join orders o on o.id = s.order_id where o.customer_id = $1::uuid", c.id.get.toString).head, "2")
      intercept[StillReferenced](s.deleteWhere[Customer](x => x.name === "Q7"))
