package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** The laboratory every suite of the slice runs against (docs/ap0/report.md 7): the cluster on 127.0.0.1:54329 (user
  * postgres, trust) or SCALA_EE_ORM_URL; creates the database `orm_ap0` if missing and the slice's schema anew.
  */
abstract class LabSuite extends munit.FunSuite:
  protected val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
  protected val url    = sys.env.getOrElse("SCALA_EE_ORM_URL", server + "orm_ap0?user=postgres")

  protected var source: JdbcSource = null
  protected var db: Database       = null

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
  protected def sql(text: String, params: String*): Vector[String | Null] =
    val c = source.lease()
    try c.query(text, params) finally c.release(false)

  protected def version(table: String, id: UUID): Long = sql(s"select version::text from $table where id = $$1::uuid", id.toString).head.nn.toLong

  /** A fixture: `n` products of two manufacturers, a customer, and `orders` orders of `lines` lines each. */
  protected def fixture(orders: Int, lines: Int): (Seq[UUID], Seq[UUID]) = db.session:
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
