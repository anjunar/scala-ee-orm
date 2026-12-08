package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP1 of 1.1 (`ORM-1.1-PLAN.md`; D3, D4, P2-F1): window functions, `distinctOn`, `sql"…".from[T]` with tenants, and late
  * rows for joined queries, the same cases on PostgreSQL and on SQLite.
  */
abstract class Wp1Suite extends munit.FunSuite:
  protected def open(): (ConnectionSource, Database)
  private var source: ConnectionSource = null
  protected var db: Database                           = null

  override def beforeAll(): Unit =
    val (s, d) = open()
    source = s; db = d
    db.recreateSchema(Reflection.of[Manufacturer], Reflection.of[Product], Reflection.of[Customer], Reflection.of[Order],
      Reflection.of[Writer], Reflection.of[Note])

  override def afterAll(): Unit = source.close()

  /** Two makers with `n` products each, named `<tag>-<maker>-<i>`, priced i. */
  private def products(tag: String, n: Int): Unit = db.session:
    val s = Session.current
    for k <- Seq("a", "b") do
      val m = Manufacturer(); m.name.set(s"$tag-$k"); s.save(m)
      for i <- 1 to n do
        val p = Product(); p.name.set(s"$tag-$k-$i"); p.price.set(BigDecimal(i)); p.manufacturer.set(Ref.of(m)); s.save(p)

  test("window functions: row_number, rank, lag and lead by partition"):
    products("w1", 3)
    db.session:
      val s = Session.current
      val rows = s.query[Product].where(_.name like "w1-%")
        .select(p => tuple(p.name.col, rowNumber.partitionBy(p.manufacturer.col).orderBy(p.price.desc),
          lag(p.price.col).partitionBy(p.manufacturer.col).orderBy(p.price.desc),
          lead(p.price.col).partitionBy(p.manufacturer.col).orderBy(p.price.desc)))
        .orderBy(_.name.asc).list
      assertEquals(rows.map(_._1), Vector("w1-a-1", "w1-a-2", "w1-a-3", "w1-b-1", "w1-b-2", "w1-b-3"))
      assertEquals(rows.map(_._2), Vector(3L, 2L, 1L, 3L, 2L, 1L))
      assertEquals(rows.map(_._3.map(_.toInt)), Vector(Some(2), Some(3), None, Some(2), Some(3), None))
      assertEquals(rows.map(_._4.map(_.toInt)), Vector(None, Some(1), Some(2), None, Some(1), Some(2)))
      val ranks = s.query[Product].where(_.name like "w1-%")
        .select(p => tuple(p.name.col, rank.orderBy(p.price.asc), denseRank.orderBy(p.price.asc))).orderBy(_.name.asc).list
      assertEquals(ranks.map(r => (r._2, r._3)), Vector((1L, 1L), (3L, 2L), (5L, 3L), (1L, 1L), (3L, 2L), (5L, 3L)))

  test("distinctOn: the first root of each group in the query's order"):
    val (c1, c2) = db.session:
      val s = Session.current
      val cs = Seq("d1", "d2").map { n => val c = Customer(); c.name.set(n); s.save(c); c }
      for c <- cs; i <- 1 to 3 do
        val o = Order(); o.customer.set(Ref.of(c)); o.note.set(Some(s"${c.name.get}-$i")); s.save(o)
      (cs(0), cs(1))
    db.session:
      val s = Session.current
      val q = s.query[Order].where(o => o.customer.is(c1) || o.customer.is(c2)).distinctOn(_.customer.col).orderBy(_.note.desc)
      val latest = q.list
      assertEquals(latest.flatMap(_.note.get).toSet, Set("d1-3", "d2-3"))
      assertEquals(latest.map(_.customer.get.id.get), Vector(c1.id.get, c2.id.get).sortBy(_.toString))
      assertEquals(q.count, 2L)
      assertEquals(q.limit(1).list.size, 1)
      intercept[UnsupportedOperationException](q.page(1))

  test("late rows for a joined query with a limit: the same pairs as without one"):
    db.session:
      val s = Session.current
      val c = Customer(); c.name.set("late"); s.save(c)
      for i <- 1 to 5 do
        val o = Order(); o.customer.set(Ref.of(c)); o.note.set(Some(s"late-$i")); s.save(o)
    db.session:
      val s   = Session.current
      val q   = s.query[Order].join(_.customer).where((o, c) => c.name === "late").orderBy((o, _) => o.note.desc)
      val all = q.list.map((o, c) => (o.note.get, c.name.get))
      assertEquals(all.map(_._1), Vector(5, 4, 3, 2, 1).map(i => Some(s"late-$i")))
      assertEquals(q.limit(2).list.map((o, c) => (o.note.get, c.name.get)), all.take(2))
      assertEquals(q.limit(2).offset(2).list.map((o, c) => (o.note.get, c.name.get)), all.slice(2, 4))
      assert(q.limit(2).compiled.sql.contains("__r"), q.limit(2).compiled.sql)

  test("sql\"…\".from[T]: a tenant's rows, its owned tables too; an undeclared tenant table is refused"):
    for (t, n) <- Seq("t-a" -> 2, "t-b" -> 3) do
      db.sessionIn(SessionScope(Some(t))):
        val s = Session.current
        val w = Writer(); w.name.set(s"$t writer"); s.save(w)
        for i <- 1 to n do
          val note = Note(); note.title.set(s"$t-$i"); note.author.set(Ref.of(w))
          val item = NoteItem(); item.text.set("x"); note.items.add(item)
          s.save(note)
    def n(rows: Vector[com.anjunar.scalaee.json.Json.Obj]): String = rows.head.render
    db.sessionIn(SessionScope(Some("t-a"))):
      val s = Session.current
      assertEquals(n(s.rows(sql"select count(*) as n from note".from[Note])), """{"n":2}""")
      assertEquals(n(s.rows(sql"select count(*) as n from note_item".from[Note])), """{"n":2}""", "an owned table")
      assertEquals(n(s.rows(sql"select count(*) as n from note x join writer w on w.id = x.author_id where w.name = ${"t-a writer"}".from[Note].from[Writer])),
        """{"n":2}""")
      intercept[Exception](s.rows(sql"select count(*) as n from note"))
      intercept[Exception](s.rows(sql"select count(*) as n from note_item"))
      intercept[Exception](s.rows(sql"select count(*) as n from note x join writer w on w.id = x.author_id".from[Note]))
    db.session:
      val s = Session.current
      assertEquals(n(s.rows(sql"select count(*) as n from note".from[Note])), """{"n":5}""", "no tenant: every row")

class Wp1PostgresSuite extends Wp1Suite:
  protected def open() =
    val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
    val admin  = new JdbcSource(server + "postgres?user=postgres")
    val c      = admin.lease()
    if c.query("select datname from pg_database where datname = 'orm_wp1'", Nil).isEmpty then c.query("create database orm_wp1", Nil)
    c.release(false)
    admin.close()
    val s = new JdbcSource(server + "orm_wp1?user=postgres")
    (s, new Database(s))

class Wp1SqliteSuite extends Wp1Suite:
  protected def open() =
    val dir = java.nio.file.Paths.get("target", "sqlite")
    java.nio.file.Files.createDirectories(dir)
    val file = dir.resolve("orm_wp1.db")
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val s = SqliteJdbcSource.file(file)
    (s, new Database(s, dialect = Sqlite.dialect))
