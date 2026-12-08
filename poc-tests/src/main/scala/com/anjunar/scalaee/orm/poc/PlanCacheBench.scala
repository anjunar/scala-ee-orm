package com.anjunar.scalaee.orm.poc

import java.util.{Properties, UUID}

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** E-O19 (5.5 point 3): `plan_cache_mode` `auto` against `force_generic_plan` for the ORM's own statements, on the
  * phase-1 aggregate (an order with three lines, discounts under the lines, a shipment with parcels).
  *
  * One unit of work: `get`, three load steps (lines, the lines' discounts, the shipment's parcels), changes at three
  * levels, one save. Each round opens a fresh connection per mode (the modes alternate, A/B), runs `perConnection`
  * units on it and closes it, so that the first executions, which `auto` plans individually, are measured as often as
  * a short-lived connection meets them. Then a steady state of `steady` units on one connection per mode.
  *
  * Run under LOADRUN.lock, pinned to the P-cores: see docs/phase1/report.md.
  */
@main def planCacheBench(rounds: Int, perConnection: Int, steady: Int, warmup: Int): Unit =
  java.util.Locale.setDefault(java.util.Locale.ROOT)
  val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
  val url    = server + "orm_bench?user=postgres"
  val admin  = new JdbcSource(server + "postgres?user=postgres")
  val a      = admin.lease()
  if a.query("select datname from pg_database where datname = 'orm_bench'", Nil).isEmpty then a.query("create database orm_bench", Nil)
  a.release(false)
  admin.close()

  val setup = new JdbcSource(url)
  val sdb   = new Database(setup)
  sdb.recreateSchema(Reflection.of[Manufacturer], Reflection.of[Product], Reflection.of[Customer], Reflection.of[Order])
  val aggregates = 200
  val ids = sdb.session:
    val s = Session.current
    val m = Manufacturer(); m.name.set("Acme"); s.save(m)
    val products = (1 to 3).map { i => val p = Product(); p.name.set(s"p$i"); p.manufacturer.set(Ref.of(m)); s.save(p); p.id.get }
    (1 to aggregates).map { _ =>
      val o = Order()
      for i <- 0 until 3 do
        val l = OrderLine(); l.product.set(Ref(products(i))); l.quantity.set(i + 1)
        for k <- 0 to i do { val d = Discount(); d.code.set(s"D$i$k"); d.percent.set(5); l.discounts.add(d) }
        o.lines.add(l)
      val sh = Shipment(); sh.carrier.set("DHL")
      for _ <- 1 to 2 do { val p = Parcel(); p.weight.set(BigDecimal(1)); sh.parcels.add(p) }
      o.shipment.set(Some(sh))
      s.save(o)
      o.id.get
    }.toVector
  setup.close()

  val modes = Vector("auto", "force_generic_plan")
  def source(mode: String): JdbcSource =
    val p = new Properties
    p.setProperty("options", s"-c plan_cache_mode=$mode")
    new JdbcSource(url, p, maxIdle = 1)

  var next = 0
  /** One unit of work; answers (nanoseconds of the whole unit, of the save alone). */
  def unit(db: Database): (Long, Long) =
    val id = ids(next % aggregates)
    next += 1
    val t0 = System.nanoTime()
    db.session:
      val s = Session.current
      import s.loaded
      val o     = s.get[Order](id)
      val lines = o.lines.loaded
      lines(0).quantity.set(lines(0).quantity.get + 1)
      val d = lines(1).discounts.loaded.snapshot.head
      d.percent.set(d.percent.get % 50 + 1)
      val sh = o.shipment.get.get
      val p  = sh.parcels.loaded(0)
      p.weight.set(p.weight.get + 1)
      val t1 = System.nanoTime()
      s.save(o)
      val t2 = System.nanoTime()
      (t2 - t0, t2 - t1)

  // warm the JIT on a throwaway connection of each mode
  for m <- modes do
    val src = source(m); val db = new Database(src)
    for _ <- 1 to warmup do unit(db)
    src.close()

  val units = modes.map(_ -> Array.fill(perConnection)(Vector.newBuilder[Long])).toMap
  val saves = modes.map(_ -> Array.fill(perConnection)(Vector.newBuilder[Long])).toMap
  for r <- 0 until rounds; m <- (if r % 2 == 0 then modes else modes.reverse) do
    val src = source(m); val db = new Database(src)
    for i <- 0 until perConnection do
      val (u, s) = unit(db)
      units(m)(i) += u
      saves(m)(i) += s
    src.close()

  def us(ns: Double): String = f"${ns / 1000}%7.1f"
  def mean(xs: Seq[Long]): Double = xs.sum.toDouble / xs.size
  def pct(xs: Seq[Long], q: Double): Long = { val s = xs.sorted; s(math.min(s.size - 1, (q * s.size).toInt)) }

  val version = { val c = new JdbcSource(url); val l = c.lease(); val v = l.query("select version()", Nil).head; l.release(false); c.close(); v }
  println(s"server: $version")
  println(s"java ${System.getProperty("java.version")}, aggregates $aggregates, rounds $rounds, units per fresh connection $perConnection, steady $steady")
  println("unit = get + 3 load steps + save (3 levels changed); times in microseconds, mean over the rounds per execution index")
  println(f"${"exec"}%4s  ${"unit auto"}%10s ${"unit generic"}%12s  ${"save auto"}%10s ${"save generic"}%12s")
  for i <- 0 until perConnection do
    val ua = units("auto")(i).result(); val ug = units("force_generic_plan")(i).result()
    val sa = saves("auto")(i).result(); val sg = saves("force_generic_plan")(i).result()
    println(f"${i + 1}%4d  ${us(mean(ua))}%10s ${us(mean(ug))}%12s  ${us(mean(sa))}%10s ${us(mean(sg))}%12s")
  for m <- modes do
    val first = units(m).take(5).flatMap(_.result()).toVector
    val rest  = units(m).drop(5).flatMap(_.result()).toVector
    println(f"$m%-20s first 5 units: mean ${us(mean(first))} us; units 6..$perConnection: mean ${us(mean(rest))} us")

  println(s"steady state, one connection per mode, after ${math.min(50, warmup)} units:")
  for m <- modes do
    val src = source(m); val db = new Database(src)
    for _ <- 1 to math.min(50, warmup) do unit(db)
    val u = Vector.newBuilder[Long]; val s = Vector.newBuilder[Long]
    for _ <- 1 to steady do
      val (a, b) = unit(db)
      u += a; s += b
    val (uu, ss) = (u.result(), s.result())
    println(f"$m%-20s unit mean ${us(mean(uu))} p50 ${us(pct(uu, 0.5).toDouble)} p99 ${us(pct(uu, 0.99).toDouble)} | save mean ${us(mean(ss))} p50 ${us(pct(ss, 0.5).toDouble)} p99 ${us(pct(ss, 0.99).toDouble)}")
    src.close()
