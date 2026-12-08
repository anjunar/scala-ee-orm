package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.Compiled
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** G4 (docs/ARCHITECTURE.md 15): the cost of building and compiling a query, measured apart from its execution, for
  * four shapes: (a) E-O7 (a): a filter, an order, a limit; (b) E-O7 (b): a join, grouping, a tuple projection;
  * (c) a navigation and an `exists` two levels deep; (d) a keyset page.
  *
  * Building needs no connection; executing runs on orm_bench with 2000 orders. Run under LOADRUN.lock, pinned to the
  * P-cores: see docs/phase2/report.md.
  */
@main def queryBench(rounds: Int, perRound: Int): Unit =
  java.util.Locale.setDefault(java.util.Locale.ROOT)
  val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
  val url    = server + "orm_bench?user=postgres"
  val admin  = new JdbcSource(server + "postgres?user=postgres")
  val a      = admin.lease()
  if a.query("select datname from pg_database where datname = 'orm_bench'", Nil).isEmpty then a.query("create database orm_bench", Nil)
  a.release(false)
  admin.close()

  val src = new JdbcSource(url)
  val db  = new Database(src)
  db.recreateSchema(Reflection.of[Manufacturer], Reflection.of[Product], Reflection.of[Customer], Reflection.of[Order])
  db.session:
    val s = Session.current
    val m = Manufacturer(); m.name.set("Acme"); s.save(m)
    val products = (1 to 3).map { i => val p = Product(); p.name.set(s"p$i"); p.manufacturer.set(Ref.of(m)); s.save(p); p }
    val customers = (0 until 100).map { i => val c = Customer(); c.name.set(s"customer $i"); s.save(c); c }
    for i <- 0 until 2000 do
      val o = Order()
      o.customer.set(Ref.of(customers(i % 100)))
      if i % 3 == 0 then o.status.set(OrderStatus.Paid)
      for k <- 0 to i % 3 do
        val l = OrderLine(); l.product.set(Ref.of(products(k))); l.quantity.set(k + 1); o.lines.add(l)
      s.save(o)
  val an = src.lease(); an.query("analyze", Nil); an.release(false)

  /** Per shape: build and compile (no I/O), and execute once. */
  def shapes(s: Session): Vector[(() => Compiled, () => Int)] =
    def a  = s.query[Order].where(o => o.status === OrderStatus.Open).orderBy(o => o.createdAt.desc).limit(3)
    def b  = s.query[Order].join(o => o.customer).where((o, c) => (c.name like "customer 1%") && o.status === OrderStatus.Paid)
      .select((o, c) => tuple(c.name.col, count)).groupBy((_, c) => c.name.col).orderBy((_, c) => c.name.asc).limit(3)
    def c  = s.query[Order].where(o => o.customer.get.get.name === "customer 7" && exists(o.lines.each.quantity >= 3))
    def d  = s.query[Order].orderBy(o => o.createdAt.asc)
    Vector(
      (() => a.compiled, () => a.list.size),
      (() => b.compiled, () => b.list.size),
      (() => c.compiled, () => c.list.size),
      (() => d.limit(21).compiled, () => d.page(20).items.size)
    )

  db.session:
    for (q, k) <- shapes(Session.current).zipWithIndex do
      val c = q._1()
      println(s"shape $k: ${c.sql}\n  params ${c.params.mkString(", ")}")

  var sink = 0L
  val names = Vector("(a) filter, order, limit", "(b) join, group, tuple", "(c) navigation, exists", "(d) keyset page")
  val build = Array.fill(4)(Vector.newBuilder[Double])
  val exec  = Array.fill(4)(Vector.newBuilder[Double])
  for r <- 0 until rounds do
    db.session:
      val s  = Session.current
      val qs = shapes(s)
      for k <- qs.indices do
        val t0 = System.nanoTime()
        var i  = 0
        while i < perRound do { sink += qs(k)._1().sql.length; i += 1 }
        val t1 = System.nanoTime()
        val n  = perRound / 20 max 1
        i = 0
        while i < n do { sink += qs(k)._2(); i += 1 }
        val t2 = System.nanoTime()
        if r > 0 then // the first round warms up
          build(k) += (t1 - t0) / 1000.0 / perRound
          exec(k) += (t2 - t1) / 1000.0 / n
  def median(v: Vector[Double]) = v.sorted.apply(v.size / 2)
  println(f"rounds $rounds (first discarded), $perRound builds and ${perRound / 20 max 1} executions per round and shape")
  for k <- names.indices do
    println(f"${names(k)}%-26s build+compile ${median(build(k).result())}%8.2f us   execute ${median(exec(k).result())}%9.1f us")
  println(s"sink $sink")
  src.close()
