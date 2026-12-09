package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.spi.Validator

/** Phase 1 (docs/phase1/report.md): aggregates deeper than one level (3.1 rule 4), owned sets and an owned to-one
  * entity, one statement per save at every depth, the assertion below the first level, moves refused, read-only
  * sessions, validation before SQL, identifiers from a cryptographic source.
  */
class Phase1Suite extends LabSuite:

  /** An order of `lines` lines, line i with i + 1 discounts, and a shipment of `parcels` parcels. */
  private def deepOrder(products: Seq[UUID], lines: Int = 3, parcels: Int = 2): Order =
    val o = Order()
    for i <- 0 until lines do
      val l = OrderLine(); l.product.set(Ref(products(i))); l.quantity.set(i + 1)
      for k <- 0 to i do
        val d = Discount(); d.code.set(s"D$i$k"); d.percent.set(5 * (k + 1)); l.discounts.add(d)
      o.lines.add(l)
    val sh = Shipment(); sh.carrier.set("DHL")
    for p <- 1 to parcels do
      val x = Parcel(); x.weight.set(BigDecimal(p) + BigDecimal("0.5")); sh.parcels.add(x)
    o.shipment.set(Some(sh))
    o

  private def saved(lines: Int = 3, parcels: Int = 2): UUID =
    val (_, products) = fixture(0, 0)
    db.session:
      val o = deepOrder(products, lines, parcels)
      Session.current.save(o)
      o.id.get

  private def discounts(order: UUID): String =
    sql("""select coalesce(string_agg(l."position" || ':' || d.code || '=' || d.percent, ',' order by l."position", d.code), '')
          |from order_line l join discount d on d.order_line_id = l.id where l.order_id = $1::uuid""".stripMargin, order.toString).head.nn

  private def parcels(order: UUID): String =
    sql("""select coalesce(string_agg(p."position" || ':' || p.weight, ',' order by p."position"), '')
          |from shipment s join parcel p on p.shipment_id = s.id where s.order_id = $1::uuid""".stripMargin, order.toString).head.nn

  test("insert: three levels, a set and a to-one entity in one statement"):
    val (_, products) = fixture(0, 0)
    db.session:
      val s      = Session.current
      val o      = deepOrder(products)
      val before = s.statementCount
      assert(s.save(o))
      assertEquals(s.statementCount - before, 1)
      assertEquals(discounts(o.id.get), "0:D00=5,1:D10=5,1:D11=10,2:D20=5,2:D21=10,2:D22=15")
      assertEquals(parcels(o.id.get), "0:1.5,1:2.5")
      assert(!s.save(o), "nothing changed after the insert")

  test("load: the to-one entity with its owner; deeper collections on access, chunked by @BatchSize"):
    val id = saved()
    db.session:
      val s = Session.current
      val o = s.get[Order](id)
      assertEquals(s.statementCount, 1)
      val sh = o.shipment.get.get
      assertEquals(sh.carrier.get, "DHL")
      assertEquals(s.statementCount, 1, "the shipment came with the order")
      assert(!sh.parcels.isLoaded, "its parcels are not loaded")
      assertEquals(sh.parcels.snapshot.map(_.weight.get), Vector(BigDecimal("1.5"), BigDecimal("2.5")))
      assertEquals(s.statementCount, 2)
      val lines = o.lines
      lines.load()
      assertEquals(s.statementCount, 3)
      assertEquals(lines(0).discounts.size, 1)
      assertEquals(s.statementCount, 4)
      assertEquals(lines(2).discounts.snapshot.map(_.code.get).toSet, Set("D20", "D21", "D22"))
      assertEquals(s.statementCount, 4, "the other lines' discounts came in the same chunk")

  test("save: changes at every level, a removed line with its discounts, in one statement"):
    val id = saved()
    db.session:
      val s = Session.current
      val o     = s.get[Order](id)
      val lines = o.lines
      val l1    = lines(1)
      val ds    = l1.discounts.snapshot.sortBy(_.code.get)
      l1.discounts.remove(ds(0))                 // delete D10
      ds(1).percent.set(12)                      // update D11
      val d = Discount(); d.code.set("N0"); d.percent.set(1)
      lines(0).discounts.add(d)           // insert under line 0
      lines(2).discounts.size             // loaded, then its line goes: cascade, not listed
      lines.removeAt(2)
      val sh = o.shipment.get.get
      sh.carrier.set("UPS")
      val x = Parcel(); x.weight.set(BigDecimal(9))
      sh.parcels.add(x)
      val before = s.statementCount
      assert(s.save(o))
      assertEquals(s.statementCount - before, 1)
      assertEquals(o.version.get, 1L)
      assert(!s.save(o))
      assertEquals(s.statementCount - before, 1)
    assertEquals(discounts(id), "0:D00=5,0:N0=1,1:D11=12")
    assertEquals(parcels(id), "0:1.5,1:2.5,2:9")
    assertEquals(sql("select carrier from shipment where order_id = $1::uuid", id.toString).head, "UPS")

  test("the to-one entity: None deletes it with its parcels, a new one is inserted"):
    val id = saved()
    db.session:
      val s = Session.current
      val o = s.get[Order](id)
      o.shipment.set(None)
      assert(s.save(o))
      assertEquals(parcels(id), "")
      assertEquals(sql("select count(*)::text from shipment where order_id = $1::uuid", id.toString).head, "0")
      val sh = Shipment(); sh.carrier.set("GLS")
      val p  = Parcel(); p.weight.set(BigDecimal(3)); sh.parcels.add(p)
      o.shipment.set(Some(sh))
      assert(s.save(o))
      assertEquals(parcels(id), "0:3")
    db.session:
      val s = Session.current
      assertEquals(s.get[Order](id).shipment.get.map(_.carrier.get), Some("GLS"))
    db.session:
      val s  = Session.current
      val o  = s.get[Order](id)
      val sh = Shipment(); sh.carrier.set("FedEx")
      o.shipment.set(Some(sh))                    // replaced in one save: delete and insert, unique at the statement's end
      assert(s.save(o))
      assertEquals(sql("select carrier from shipment where order_id = $1::uuid", id.toString), Vector("FedEx"))
      assertEquals(parcels(id), "")

  test("unloaded deeper collections are not part of the diff; a write to one loads it first"):
    val id = saved()
    db.session:
      val s = Session.current
      val o = s.get[Order](id)
      o.lines(2).quantity.set(30)
      assert(s.save(o))
      assertEquals(discounts(id), "0:D00=5,1:D10=5,1:D11=10,2:D20=5,2:D21=10,2:D22=15")
      val d = Discount(); d.code.set("D01"); d.percent.set(1)
      o.lines(0).discounts.add(d)
      assertEquals(o.lines(0).discounts.size, 2)
      assert(s.save(o))
      assertEquals(discounts(id), "0:D00=5,0:D01=1,1:D10=5,1:D11=10,2:D20=5,2:D21=10,2:D22=15")

  test("the assertion below the first level: a discount gone behind the version's back is AggregateDamaged"):
    val id = saved()
    db.session:
      val s = Session.current
      val o  = s.get[Order](id)
      val ds = o.lines(1).discounts.snapshot.sortBy(_.code.get)
      sql("delete from discount where id = $1::uuid", ds(0).id.get.toString) // another writer, no version bump
      ds(0).percent.set(50)
      o.note.set(Some("not written"))
      intercept[AggregateDamaged](s.save(o))
    assertEquals(sql("select coalesce(note, '-') from orders where id = $1::uuid", id.toString).head, "-")
    assertEquals(version("orders", id), 0L)

  test("StaleAggregate on a deeper load step: the root changed after the owner was loaded"):
    val id = saved()
    db.session:
      val s = Session.current
      val o = s.get[Order](id)
      sql("update orders set version = version + 1 where id = $1::uuid", id.toString)
      intercept[StaleAggregate](o.shipment.get.get.parcels.size)

  test("D-S4 (WP16): a read-only session's lazy load after another writer's save takes the current rows"):
    val id = saved()
    db.readOnlySession:
      val o = Session.current.get[Order](id)
      db.session { val s = Session.current; val w = s.get[Order](id); w.lines.removeAt(0); s.save(w) }
      assertEquals(o.lines.size, 2, "the rows as they are now, no StaleAggregate")
      assertEquals(o.shipment.get.get.parcels.size, 2)
    val gone = saved()
    db.readOnlySession:
      val o = Session.current.get[Order](gone)
      db.session { val s = Session.current; s.delete(s.get[Order](gone)) }
      assertEquals(o.lines.size, 0, "deleted meanwhile: nothing is there now")
    // a writing session keeps StaleAggregate (the test above)

  test("an owned entity does not move between owners (3.1 rule 2)"):
    val (a, b) = (saved(), saved())
    db.session:
      val s = Session.current
      val (oa, ob) = (s.get[Order](a), s.get[Order](b))
      val line = oa.lines.removeAt(0)
      ob.lines.add(line)
      intercept[IllegalArgumentException](s.saveAll(Seq(oa, ob)))
      val twice = OrderLine(); twice.product.set(oa.lines(0).product.get)
      val c = Order(); c.lines.add(twice); c.lines.add(twice)
      intercept[IllegalArgumentException](s.save(c))

  test("readOnly: loads on access as usual, save refuses the aggregate"):
    val id = saved()
    db.readOnlySession:
      val s = Session.current
      val o = s.get[Order](id)
      assertEquals(o.lines.size, 3)
      o.note.set(Some("no"))
      intercept[IllegalStateException](s.save(o))
      assertEquals(s.statementCount, 2)

  test("validation runs before any SQL (8.3)"):
    val (_, products) = fixture(0, 0)
    val strict = new Database(source, validator = {
      case o: Order if o.lines.snapshot.exists(_.quantity.get <= 0) => throw new IllegalArgumentException("quantity must be positive")
      case _                                                         => ()
    })
    strict.session:
      val s = Session.current
      val o = deepOrder(products, lines = 1)
      o.lines(0).quantity.set(0)
      intercept[IllegalArgumentException](s.save(o))
      assertEquals(s.statementCount, 0)
      o.lines(0).quantity.set(1)
      assert(s.save(o))

  test("Uuid7: version 7, RFC variant, ascending within a millisecond"):
    val ids = Vector.fill(5000)(Uuid7.next())
    assert(ids.forall(u => u.version == 7 && u.variant == 2))
    assert(ids.sliding(2).forall { case Seq(x, y) => x.compareTo(y) < 0; case _ => true })
    assertEquals(ids.distinct.size, ids.size)

  test("@Embedded: prefixed columns of the owner, merged into, masked like the owner's own"):
    val m = db.mappingOf(com.anjunar.scalaee.reflection.Reflection.of[Customer])
    assertEquals(m.columns.map(_.column), Vector("id", "version", "name", "phones", "address_street", "address_city", "address_zip"))
    val id = db.session:
      val s = Session.current
      val c = Customer(); c.name.set("Eve"); c.address.street.set("Main St 1"); c.address.city.set("Bonn")
      s.save(c)
      c.id.get
    db.session:
      val s = Session.current
      val c = s.get[Customer](id)
      assertEquals((c.address.street.get, c.address.city.get, c.address.zip.get), ("Main St 1", "Bonn", None))
      sql("update customer set name = 'Eve elsewhere' where id = $1::uuid", id.toString) // outside the mask
      c.address.zip.set(Some("53111"))
      assert(s.save(c))
      assert(!s.save(c))
    assertEquals(sql("select name || '|' || address_city || '|' || address_zip from customer where id = $1::uuid", id.toString).head,
      "Eve elsewhere|Bonn|53111")
