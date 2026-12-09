package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** F-C4-11: `session.insert` (written, not kept), `detach` and `clear`, on PostgreSQL and SQLite. */
class FC411Suite extends LabSuite:

  private val Chunk = 256 * 1024
  private val MiB   = 1024L * 1024

  private def used(): Long =
    for _ <- 1 to 3 do System.gc()
    val r = Runtime.getRuntime
    r.totalMemory - r.freeMemory

  private def count(src: ConnectionSource, table: String): Int =
    val c = src.lease()
    try c.query(s"select count(*) from $table", Nil).head.nn.toInt finally c.release(false)

  private object Rejected extends RuntimeException("rejected")

  /** 200 chunks of 256 KiB in one transaction: what the session holds at its end, in bytes (roughly, after a GC). */
  private def upload(on: Database, insert: Boolean, reject: Boolean): (Long, Vector[(UUID, Fc411Chunk)]) =
    var held = 0L
    val kept = Vector.newBuilder[(UUID, Fc411Chunk)]
    on.session:
      val s      = Session.current
      val before = used()
      try
        s.transaction:
          for i <- 0 until 200 do
            val c = Fc411Chunk(); c.seq.set(i); c.data.set(Some(Array.fill[Byte](Chunk)(i.toByte)))
            if insert then s.insert(c) else s.save(c)
            if i % 50 == 0 then kept += c.id.get -> c
          held = used() - before
          if reject then throw Rejected
      catch case Rejected => ()
    println(s"[fc411] ${if insert then "insert" else "save"}: the session held about ${held / MiB} MiB at the end of the transaction")
    (held, kept.result())

  private def chunks(on: Database, src: ConnectionSource): Unit =
    on.recreateSchema(Reflection.of[Fc411Chunk])
    val (held, kept) = upload(on, insert = true, reject = false)
    assert(held < 24 * MiB, s"insert: the session held ${held / MiB} MiB of a 50 MiB upload")
    assertEquals(count(src, "fc411_chunk"), 200)
    // a rejected upload rolls back completely
    val (_, rejected) = upload(on, insert = true, reject = true)
    assertEquals(count(src, "fc411_chunk"), 200, "the rejected upload left no row")
    on.session:
      val s = Session.current
      assertEquals(s.find[Fc411Chunk](rejected.head._1), None)
      // an inserted instance is detached: refused by save, a get loads a new instance
      val (id, c) = kept(1)
      val e = intercept[IllegalStateException](s.save(c))
      assert(e.getMessage.contains("was detached from its session"), e.getMessage)
      intercept[IllegalStateException](s.delete(c))
      val fresh = s.get[Fc411Chunk](id)
      assert(!(fresh eq c))
      assertEquals((fresh.seq.get, fresh.version.get, fresh.data.get.map(_.toSeq)), (50, c.version.get, c.data.get.map(_.toSeq)))
      // a root this session read is not inserted again
      intercept[IllegalArgumentException](s.insert(fresh))
      // the session works on after a rollback in it
      try s.transaction { val x = Fc411Chunk(); x.seq.set(-1); s.insert(x); throw Rejected } catch case Rejected => ()
      val y = Fc411Chunk(); y.seq.set(-2); s.insert(y)
      assertEquals(s.find[Fc411Chunk](y.id.get).map(_.seq.get), Some(-2))
    assertEquals(count(src, "fc411_chunk"), 201)

  test("PostgreSQL: 200 inserts of 256 KiB in one transaction hold no more than a chunk; a rollback removes every row"):
    chunks(db, source)
    // the same upload with save keeps every chunk until the session ends: what insert avoids
    val (held, _) = upload(db, insert = false, reject = true)
    assert(held > 40 * MiB, s"save: the session held ${held / MiB} MiB")

  private def liteFile(n: String) =
    val file = java.nio.file.Paths.get("target", "sqlite", n)
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    SqliteJdbcSource.file(file)

  test("SQLite: the same chunks"):
    val lite = liteFile("orm_fc411.db")
    try chunks(new Database(lite, dialect = Sqlite.dialect), lite)
    finally lite.close()

  private def orders(on: Database): (UUID, UUID) = on.session:
    val s = Session.current
    val c = Customer(); c.name.set("Ada"); s.save(c)
    def order(note: String) =
      val o = Order(); o.customer.set(Ref.of(c)); o.note.set(Some(note))
      val l = OrderLine(); l.quantity.set(2); o.lines.add(l)
      s.save(o); o.id.get
    (order("one"), order("two"))

  private def detaching(on: Database): Unit =
    val (a, b) = orders(on)
    on.session:
      val s = Session.current
      // without pending changes
      val o = s.get[Order](a)
      s.detach(o)
      s.detach(o) // again: nothing
      val again = s.get[Order](a)
      assert(!(again eq o), "a get after detach loads a new instance")
      intercept[NotLoaded](o.lines.size)
      assert(intercept[IllegalStateException](s.save(o)).getMessage.contains("load it again"))
      intercept[IllegalArgumentException](s.detach(Order()))
      // with pending changes: refused, held; with discard: dropped
      again.note.set(Some("changed"))
      val e = intercept[IllegalStateException](s.detach(again))
      assert(e.getMessage.contains("save it first, or detach(root, discard = true)"), e.getMessage)
      assert(s.get[Order](a) eq again, "still held")
      s.detach(again, discard = true)
      assertEquals(s.get[Order](a).note.get, Some("one"), "the change was dropped, never written")
      // a change in an owned collection counts
      val withLines = s.get[Order](a)
      withLines.lines.iterator.next().quantity.set(9)
      intercept[IllegalStateException](s.detach(withLines))
      s.detach(withLines, discard = true)
      assertEquals(s.get[Order](a).lines.iterator.next().quantity.get, 2)
    // clear: refused while a root has unsaved changes, then with discard
    on.session:
      val s = Session.current
      val x = s.get[Order](a); val y = s.get[Order](b)
      y.note.set(Some("pending"))
      val e = intercept[IllegalStateException](s.clear())
      assert(e.getMessage.contains(s"Order $b"), e.getMessage)
      assert(s.get[Order](a) eq x, "nothing changed")
      s.clear(discard = true)
      assert(!(s.get[Order](a) eq x))
      assertEquals(s.get[Order](b).note.get, Some("two"))
      intercept[IllegalStateException](s.save(y))
      s.clear()
      assert(intercept[IllegalStateException](s.save(x)).getMessage.contains("was detached"))
    // a rollback after a save and a detach: the database as before, the instance detached, the session consistent
    on.session:
      val s = Session.current
      val o = s.get[Order](a)
      val v = o.version.get
      try
        s.transaction:
          o.note.set(Some("in the transaction")); s.save(o)
          s.detach(o)
          throw Rejected
      catch case Rejected => ()
      assertEquals(o.version.get, v, "the version put back, as the database's")
      intercept[IllegalStateException](s.save(o))
      val fresh = s.get[Order](a)
      assertEquals((fresh.note.get, fresh.version.get), (Some("one"), v))
      fresh.note.set(Some("after")); assert(s.save(fresh))
    on.session(assertEquals(Session.current.get[Order](a).note.get, Some("after")))

  test("PostgreSQL: detach and clear, with and without pending changes, find after detach, the detached save refused"):
    detaching(db)

  test("SQLite: the same"):
    val lite = liteFile("orm_fc411_detach.db")
    try
      val on = new Database(lite, dialect = Sqlite.dialect)
      on.recreateSchema(Reflection.of[Manufacturer], Reflection.of[Product], Reflection.of[Customer], Reflection.of[Order])
      detaching(on)
    finally lite.close()
