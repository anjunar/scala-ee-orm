package g3

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.poc.*

/** G3-F3 (docs/perf-alloc/report.md): the ORM's page of the G3 bench alone, on the data an earlier `g3Bench` run left in
  * `orm_g3`, for an allocation profile (run it with JFR) and the bytes the calling thread allocates per page.
  * Arguments: pages to warm up, pages to measure.
  */
object G3AllocProbe:
  def main(args: Array[String]): Unit =
    val warm    = args.headOption.fold(2000)(_.toInt)
    val measure = args.lift(1).fold(2000)(_.toInt)
    val server  = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
    val src     = new JdbcSource(server + "orm_g3?user=postgres")
    val db      = new Database(src)
    val ids =
      val c = src.lease()
      try c.query("select id::text from orders order by id", Nil).map(x => UUID.fromString(x.nn)) finally c.release(false)
    require(ids.size == 5000, s"orm_g3 holds ${ids.size} orders; run g3Bench first")
    val starts = ids.grouped(50).map(_.head).toVector.dropRight(1)
    var sink   = 0L
    def page(start: UUID): Unit = db.session:
      val s    = Session.current
      val page = s.query[Order].where(o => o.id >= start).orderBy(o => o.id.asc).limit(50).list
      for o <- page do
        sink += o.shipment.get.map(_.carrier.get.length).getOrElse(0)
        for l <- o.lines.iterator do
          sink += l.quantity.get
          for d <- l.discounts.iterator do sink += d.percent.get
    val alloc = java.lang.management.ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
    for i <- 0 until warm do page(starts(i % starts.size))
    val a0 = alloc.getCurrentThreadAllocatedBytes
    val t0 = System.nanoTime()
    for i <- 0 until measure do page(starts(i % starts.size))
    val t1 = System.nanoTime()
    val a1 = alloc.getCurrentThreadAllocatedBytes
    println(f"[alloc-probe] $measure pages: ${(a1 - a0) / 1024.0 / measure}%.1f KiB and ${(t1 - t0) / 1000.0 / measure}%.0f us per page (mean, not pinned) sink $sink")
    src.close()
