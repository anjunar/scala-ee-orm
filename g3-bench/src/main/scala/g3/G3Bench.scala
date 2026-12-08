package g3

import java.sql.{Connection, DriverManager}
import java.util.UUID

import scala.jdk.CollectionConverters.*

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.poc.*
import com.anjunar.scalaee.reflection.Reflection
import org.hibernate.SessionFactory
import org.hibernate.cfg.Configuration

/** G3 (docs/ARCHITECTURE.md 15): the ORM against Hibernate 7.4 and hand-written JDBC, on the same tables and data.
  *
  * Two workloads. (P) a page of 50 aggregates by id: the orders with their shipment, then every order's lines and every
  * line's discounts, read in chunks of 16 and 32 owners (`@BatchSize` on both sides). (S) a save: one order loaded with
  * its lines, one line's quantity and the note changed, a line with a discount added (even visits) or the last line
  * removed (odd visits), written. Per operation: time (p50, p99), statements, bytes allocated by the calling thread.
  * The three contenders alternate per round, so that drift hits all of them.
  *
  * Loopback only: no network hop (G3 asks for one). Run under LOADRUN.lock, pinned to the P-cores.
  */
@main def g3Bench(rounds: Int, perRound: Int, flags: String*): Unit =
  java.util.Locale.setDefault(java.util.Locale.ROOT)
  java.util.logging.Logger.getLogger("").setLevel(java.util.logging.Level.WARNING)
  java.util.logging.Logger.getLogger("org.hibernate").setLevel(java.util.logging.Level.SEVERE)
  val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
  val url    = server + "orm_g3?user=postgres"
  val admin  = new JdbcSource(server + "postgres?user=postgres")
  val a      = admin.lease()
  if a.query("select datname from pg_database where datname = 'orm_g3'", Nil).isEmpty then a.query("create database orm_g3", Nil)
  a.release(false)
  admin.close()

  // ---- data: 5000 orders of 100 customers, 1 to 5 lines with 0 to 2 discounts each, a shipment each ---------------
  val src = new JdbcSource(url)
  val db  = new Database(src)
  val orders = 5000
  // the flag `reuse` keeps the data of an earlier run (for quick checks; a measured run builds it afresh)
  val existing =
    if !flags.contains("reuse") then Vector.empty
    else
      val c = src.lease()
      try c.query("select id::text from orders order by id", Nil).map(x => UUID.fromString(x.nn)) catch case _: Exception => Vector.empty
      finally c.release(false)
  val ids = if existing.size == orders then existing.sorted else db.session:
    db.recreateSchema(Reflection.of[Manufacturer], Reflection.of[Product], Reflection.of[Customer], Reflection.of[Order])
    val s = Session.current
    val m = Manufacturer(); m.name.set("Acme"); s.save(m)
    val products  = (0 until 20).map { i => val p = Product(); p.name.set(s"p$i"); p.price.set(BigDecimal(i + 1)); p.manufacturer.set(Ref.of(m)); s.save(p); p }
    val customers = (0 until 100).map { i => val c = Customer(); c.name.set(s"customer $i"); s.save(c); c }
    (0 until orders).map { i =>
      val o = Order()
      o.customer.set(Ref.of(customers(i % 100)))
      for k <- 0 to i % 5 do
        val l = OrderLine(); l.product.set(Ref.of(products((i + k) % 20))); l.quantity.set(k + 1)
        for d <- 0 until k % 3 do { val x = Discount(); x.code.set(s"D$d"); x.percent.set(5); l.discounts.add(x) }
        o.lines.add(l)
      val sh = Shipment(); sh.carrier.set(if i % 2 == 0 then "DHL" else "UPS"); o.shipment.set(Some(sh))
      s.save(o)
      o.id.get
    }.toVector.sorted
  locally { val c = src.lease(); c.query("vacuum analyze", Nil); c.release(false) }
  val pageStarts = ids.grouped(50).map(_.head).toVector.dropRight(1)
  val saveIds    = ids.zipWithIndex.collect { case (id, i) if i % 7 == 0 => id }

  // ---- Hibernate 7.4 ------------------------------------------------------------------------------------------------
  val cfg = new Configuration()
  Seq(classOf[HOrder], classOf[HOrderLine], classOf[HDiscount], classOf[HShipment], classOf[HCustomer], classOf[HProduct])
    .foreach(c => cfg.addAnnotatedClass(c))
  cfg.setProperty("hibernate.connection.url", url)
  cfg.setProperty("hibernate.connection.pool_size", "2")
  cfg.setProperty("hibernate.hbm2ddl.auto", "none")
  cfg.setProperty("hibernate.jdbc.batch_size", "16")
  cfg.setProperty("hibernate.order_inserts", "true")
  cfg.setProperty("hibernate.order_updates", "true")
  cfg.setProperty("hibernate.session_factory.statement_inspector", "g3.Counter")
  val sf: SessionFactory = cfg.buildSessionFactory()

  // ---- hand-written JDBC ------------------------------------------------------------------------------------------
  val con: Connection = DriverManager.getConnection(url)
  var jdbcStatements = 0L

  var sink = 0L
  val alloc = java.lang.management.ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
  def allocated = alloc.getCurrentThreadAllocatedBytes

  var ormPageDb = 0L; var ormSaveDb = 0L
  var logged = false

  // (P) the page
  def ormPage(start: UUID): Long = db.session:
    val s    = Session.current
    val page = s.query[Order].where(o => o.id >= start).orderBy(o => o.id.asc).limit(50).list
    var n    = 0L
    for o <- page do
      n += o.shipment.get.map(_.carrier.get.length).getOrElse(0)
      for l <- o.lines.loaded.iterator do
        n += l.quantity.get
        for d <- l.discounts.loaded.iterator do n += d.percent.get
    sink += n
    ormPageDb += s.statementNanos
    if !logged then { logged = true; println("ORM page statements:" + s.log.map(x => "\n  " + x.take(150)).mkString) }
    s.statementCount
  def hibPage(start: UUID): Long =
    val before = Counter.statements.get
    val em     = sf.openSession()
    em.setDefaultReadOnly(true)
    val tx = em.beginTransaction()
    val page = em.createQuery("select o from HOrder o left join fetch o.shipment where o.id >= :s order by o.id", classOf[HOrder])
      .setParameter("s", start).setMaxResults(50).getResultList.asScala
    var n = 0L
    for o <- page do
      n += (if o.shipment == null then 0 else o.shipment.carrier.length)
      for l <- o.lines.asScala do
        n += l.quantity
        for d <- l.discounts.asScala do n += d.percent
    tx.commit()
    em.close()
    sink += n
    Counter.statements.get - before
  def jdbcPage(start: UUID): Long =
    val before = jdbcStatements
    val ps = con.prepareStatement(
      "select o.id, o.version, o.status, o.customer_id, o.note, o.created_at, s.id, s.carrier from orders o " +
        "left join shipment s on s.order_id = o.id where o.id >= ? order by o.id limit 50")
    ps.setObject(1, start)
    val rs = ps.executeQuery(); jdbcStatements += 1
    val orderIds = Vector.newBuilder[UUID]
    var n = 0L
    while rs.next() do
      orderIds += rs.getObject(1, classOf[UUID]); rs.getLong(2); rs.getString(3); rs.getObject(4); rs.getString(5)
      rs.getTimestamp(6); val c = rs.getString(8); if c != null then n += c.length
    ps.close()
    val chunks = orderIds.result().grouped(16)
    val lineIds = Vector.newBuilder[UUID]
    for chunk <- chunks do
      val pl = con.prepareStatement("select id, order_id, position, product_id, quantity from order_line where order_id = any(?) order by order_id, position")
      pl.setArray(1, con.createArrayOf("uuid", chunk.toArray[AnyRef]))
      val r = pl.executeQuery(); jdbcStatements += 1
      while r.next() do { lineIds += r.getObject(1, classOf[UUID]); r.getObject(4); n += r.getInt(5) }
      pl.close()
    for chunk <- lineIds.result().grouped(32) do
      val pd = con.prepareStatement("select id, order_line_id, code, percent from discount where order_line_id = any(?)")
      pd.setArray(1, con.createArrayOf("uuid", chunk.toArray[AnyRef]))
      val r = pd.executeQuery(); jdbcStatements += 1
      while r.next() do { r.getString(3); n += r.getInt(4) }
      pd.close()
    sink += n
    jdbcStatements - before

  // (S) the save
  def ormSave(id: UUID, visit: Int): Long = db.session:
    val s = Session.current
    val o = s.get[Order](id)
    val lines = o.lines.loaded
    lines(0).quantity.set(lines(0).quantity.get + 1)
    o.note.set(Some(s"visit $visit"))
    if visit % 2 == 0 then
      val l = OrderLine(); l.quantity.set(7); val d = Discount(); d.code.set("NEW"); d.percent.set(3); l.discounts.add(d); lines.add(l)
    else lines.removeAt(lines.size - 1)
    s.save(o)
    ormSaveDb += s.statementNanos
    s.statementCount
  def hibSave(id: UUID, visit: Int): Long =
    val before = Counter.statements.get
    val em     = sf.openSession()
    val tx     = em.beginTransaction()
    val o      = em.find(classOf[HOrder], id)
    o.lines.get(0).quantity += 1
    o.note = s"visit $visit"
    if visit % 2 == 0 then
      val l = new HOrderLine(); l.id = UUID.randomUUID(); l.quantity = 7
      val d = new HDiscount(); d.id = UUID.randomUUID(); d.code = "NEW"; d.percent = 3; l.discounts.add(d)
      o.lines.add(l)
    else o.lines.remove(o.lines.size - 1)
    tx.commit()
    em.close()
    Counter.statements.get - before
  def jdbcSave(id: UUID, visit: Int): Long =
    val before = jdbcStatements
    con.setAutoCommit(false)
    val po = con.prepareStatement("select version from orders where id = ?")
    po.setObject(1, id); val ro = po.executeQuery(); ro.next(); val version = ro.getLong(1); po.close(); jdbcStatements += 1
    val pl = con.prepareStatement("select id, position, quantity from order_line where order_id = ? order by position")
    pl.setObject(1, id); val rl = pl.executeQuery(); jdbcStatements += 1
    val lines = Vector.newBuilder[(UUID, Int, Int)]
    while rl.next() do lines += ((rl.getObject(1, classOf[UUID]), rl.getInt(2), rl.getInt(3)))
    pl.close()
    val ls = lines.result()
    val pu = con.prepareStatement("update orders set note = ?, version = version + 1 where id = ? and version = ?")
    pu.setString(1, s"visit $visit"); pu.setObject(2, id); pu.setLong(3, version)
    if pu.executeUpdate() != 1 then throw new IllegalStateException("stale"); pu.close(); jdbcStatements += 1
    val pq = con.prepareStatement("update order_line set quantity = ? where id = ?")
    pq.setInt(1, ls(0)._3 + 1); pq.setObject(2, ls(0)._1); pq.executeUpdate(); pq.close(); jdbcStatements += 1
    if visit % 2 == 0 then
      val lid = UUID.randomUUID()
      val pi = con.prepareStatement("insert into order_line (id, order_id, position, product_id, quantity) values (?, ?, ?, null, 7)")
      pi.setObject(1, lid); pi.setObject(2, id); pi.setInt(3, ls.map(_._2).max + 1); pi.executeUpdate(); pi.close(); jdbcStatements += 1
      val pd = con.prepareStatement("insert into discount (id, order_line_id, code, percent) values (?, ?, 'NEW', 3)")
      pd.setObject(1, UUID.randomUUID()); pd.setObject(2, lid); pd.executeUpdate(); pd.close(); jdbcStatements += 1
    else
      val pd = con.prepareStatement("delete from order_line where id = ?")
      pd.setObject(1, ls.last._1); pd.executeUpdate(); pd.close(); jdbcStatements += 1
    con.commit()
    con.setAutoCommit(true)
    jdbcStatements - before

  // ---- statement shapes on one connection: where the ORM's time per load step goes ----------------------------------
  locally {
    val ids16 = ids.take(16)
    val arr   = ids16.mkString("{", ",", "}")
    val nested = "select json_build_array(o0.\"id\", o0.\"version\", coalesce((select json_agg(json_build_array(c.\"id\", c.\"product_id\", c.\"quantity\") order by c.\"position\") from \"order_line\" c where c.\"order_id\" = o0.\"id\"), '[]'::json))::text from \"orders\" o0 where o0.\"id\" = any($1::uuid[])"
    val flatJson = "select json_build_array(o0.\"id\", o0.\"version\", case when c.\"id\" is null then null else json_build_array(c.\"id\", c.\"product_id\", c.\"quantity\") end)::text from \"orders\" o0 left join \"order_line\" c on c.\"order_id\" = o0.\"id\" where o0.\"id\" = any($1::uuid[]) order by o0.\"id\", c.\"position\""
    val lc = src.lease()
    def time(label: String, n: Int)(f: => Int): Unit =
      for _ <- 0 until n do sink += f // warm-up
      val t0 = System.nanoTime(); var i = 0
      while i < n do { sink += f; i += 1 }
      println(f"  $label%-58s ${(System.nanoTime() - t0) / 1000.0 / n}%8.1f us")
    println("statement shapes, one load step of Order.lines for 16 orders, 3000 executions each on one connection:")
    time("ORM path, nested json_agg per owner (load step before G3-F1)", 3000)(lc.query(nested, Seq(arr)).size)
    time("ORM path, one json row per element (load step since G3-F1)", 3000)(lc.query(flatJson, Seq(arr)).size)
    time("plain JDBC, typed columns, uuid[] bound as an array", 3000) {
      val p = con.prepareStatement("select id, order_id, position, product_id, quantity from order_line where order_id = any(?) order by order_id, position")
      p.setArray(1, con.createArrayOf("uuid", ids16.toArray[AnyRef])); val r = p.executeQuery(); var k = 0
      while r.next() do { r.getObject(1, classOf[UUID]); r.getObject(4); k += r.getInt(5) }
      p.close(); k
    }
    time("plain JDBC, the ORM's nested statement, text parameter", 3000) {
      val p = con.prepareStatement(nested.replace("$1", "?")); p.setString(1, arr); val r = p.executeQuery(); var k = 0
      while r.next() do k += r.getString(1).length
      p.close(); k
    }
    lc.release(false)
  }

  // ---- the runs -----------------------------------------------------------------------------------------------------
  val names = Vector("ORM", "Hibernate 7.4", "JDBC by hand")
  val pageFns: Vector[UUID => Long]       = Vector(ormPage, hibPage, jdbcPage)
  val saveFns: Vector[(UUID, Int) => Long] = Vector(ormSave, hibSave, jdbcSave)
  val pageTimes = Array.fill(3)(Vector.newBuilder[Long]); val saveTimes = Array.fill(3)(Vector.newBuilder[Long])
  val pageStmts = Array.fill(3)(0L); val saveStmts = Array.fill(3)(0L)
  val pageAlloc = Array.fill(3)(0L); val saveAlloc = Array.fill(3)(0L)
  var pageOps = 0L; var saveOps = 0L
  // every contender saves its own subset of orders, so that no save meets another's version
  val saveSets = Vector(saveIds.indices.filter(_ % 3 == 0).map(saveIds), saveIds.indices.filter(_ % 3 == 1).map(saveIds),
    saveIds.indices.filter(_ % 3 == 2).map(saveIds))
  val visits = Array.fill(3)(0)
  var pageNo = 0
  for r <- 0 until rounds do
    val measure = r > 0 // the first round warms up
    if r == 1 then { ormPageDb = 0L; ormSaveDb = 0L }
    for k <- 0 until 3 do
      val c = (k + r) % 3
      // pages
      val a0 = allocated
      var i = 0
      while i < perRound do
        val start = pageStarts((pageNo + i) % pageStarts.size)
        val t0 = System.nanoTime(); val st = pageFns(c)(start); val t1 = System.nanoTime()
        if measure then { pageTimes(c) += (t1 - t0); pageStmts(c) += st }
        i += 1
      if measure then pageAlloc(c) += allocated - a0
      // saves
      val a1 = allocated
      i = 0
      while i < perRound do
        val set = saveSets(c)
        val id  = set(visits(c) % set.size)
        val visit = visits(c) / set.size
        visits(c) += 1
        val t0 = System.nanoTime(); val st = saveFns(c)(id, visit); val t1 = System.nanoTime()
        if measure then { saveTimes(c) += (t1 - t0); saveStmts(c) += st }
        i += 1
      if measure then saveAlloc(c) += allocated - a1
    pageNo += perRound
    if measure then { pageOps += perRound; saveOps += perRound }

  def pct(v: Vector[Long], p: Double) = { val s = v.sorted; s(((s.size - 1) * p).round.toInt) / 1000.0 }
  println(s"server: ${db.session(Session.current.rows(sql"select version() as v").head.render)}")
  println(f"java ${System.getProperty("java.version")}, orders $orders, rounds $rounds (first discarded), $perRound operations per round, workload and contender")
  println("(P) a page of 50 orders with shipment, lines (chunks of 16 owners) and discounts (chunks of 32 owners)")
  println(f"${"contender"}%-16s ${"p50 us"}%10s ${"p99 us"}%10s ${"statements"}%11s ${"KiB alloc"}%10s")
  for c <- 0 until 3 do
    val t = pageTimes(c).result()
    println(f"${names(c)}%-16s ${pct(t, 0.5)}%10.1f ${pct(t, 0.99)}%10.1f ${pageStmts(c).toDouble / pageOps}%11.2f ${pageAlloc(c) / 1024.0 / pageOps}%10.1f")
  println("(S) load one order with its lines, change a line and the note, add a line with a discount or remove the last, save")
  println(f"${"contender"}%-16s ${"p50 us"}%10s ${"p99 us"}%10s ${"statements"}%11s ${"KiB alloc"}%10s")
  for c <- 0 until 3 do
    val t = saveTimes(c).result()
    println(f"${names(c)}%-16s ${pct(t, 0.5)}%10.1f ${pct(t, 0.99)}%10.1f ${saveStmts(c).toDouble / saveOps}%11.2f ${saveAlloc(c) / 1024.0 / saveOps}%10.1f")
  println(f"ORM: waiting for statements (lease, round trip, text rows) ${ormPageDb * 100.0 / pageTimes(0).result().sum}%.0f %% of the page time, ${ormSaveDb * 100.0 / saveTimes(0).result().sum}%.0f %% of the save time")
  println(s"sink $sink")
  sf.close(); con.close(); src.close()
