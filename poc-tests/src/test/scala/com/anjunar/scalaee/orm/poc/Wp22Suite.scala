package com.anjunar.scalaee.orm.poc

import java.time.{Instant, LocalDate, LocalDateTime}

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP22 (docs/wp22/report.md): the query language covers what the stack still wrote as SQL. Correlated subqueries
  * (`existsIn`, G4) and a self-join (G3), dates and times (G1), wide rows (G2), `coalesce` of an aggregate (G5), the
  * languages of a localized member (G6), elements in a projection (G7), trigram similarity (G9) and literal text
  * matches (G11); on PostgreSQL and SQLite.
  */
class Wp22Suite extends LabSuite:

  private val model = Seq(Reflection.of[W22Visit], Reflection.of[W22Report], Reflection.of[W22Tag], Reflection.of[W22Post])

  private def sqlite[A](name: String, locales: Seq[String] = Nil)(body: Database => A): A =
    val file = java.nio.file.Paths.get("target", "sqlite", s"orm_wp22_$name.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try body(new Database(lite, dialect = Sqlite.dialect, locales = locales))
    finally lite.close()

  /** Sessions a (/a, /b, /c), b (/a_x/1, /axb/2) and c (/a); an open report on a2, a resolved one on b1. */
  private def visits(d: Database): Unit =
    d.recreateSchema(model*)
    d.session:
      val s = Session.current
      def visit(session: String, number: Int, path: String, start: String, end: Option[String], amount: Int): W22Visit =
        val v = W22Visit(); v.session.set(session); v.number.set(number); v.path.set(path)
        v.startedAt.set(Instant.parse(start)); v.endedAt.set(end.map(Instant.parse))
        v.day.set(LocalDate.parse(start.take(10))); v.at.set(LocalDateTime.parse(start.dropRight(1)))
        v.amount.set(BigDecimal(amount)); s.save(v); v
      visit("a", 1, "/a", "2025-12-31T23:59:59.900Z", None, 1)
      val a2 = visit("a", 2, "/b", "2026-01-01T00:00:10.100Z", Some("2026-01-01T00:01:10.100Z"), 2)
      visit("a", 3, "/c", "2026-02-03T04:05:06Z", Some("2026-02-03T04:05:05Z"), 3)
      val b1 = visit("b", 1, "/a_x/1", "2026-02-10T10:00:00Z", None, 4)
      visit("b", 2, "/axb/2", "2026-02-10T10:00:30.500Z", None, 5)
      visit("c", 1, "/a", "2026-03-01T12:00:00Z", None, 6)
      def report(v: W22Visit, resolved: Boolean) = { val r = W22Report(); r.visit.set(Ref.of(v)); r.resolved.set(resolved); s.save(r) }
      report(a2, resolved = false)
      report(b1, resolved = true)

  private def names(q: Query[W22Visit]): Vector[String] =
    q.orderBy(_.session.asc).orderBy(_.number.asc).list.map(v => v.session.get + v.number.get)

  private def correlated(d: Database): Unit =
    visits(d)
    d.session:
      val s = Session.current
      // another root that names the outer row (G4)
      assertEquals(names(s.query[W22Visit].where(v => existsIn[W22Report](x => x.visit.col === v.ref && x.resolved === false))), Vector("a2"))
      assertEquals(names(s.query[W22Visit].where(v => v.path === "/a" || existsIn[W22Report](x => x.visit.col === v.ref))),
        Vector("a1", "a2", "b1", "c1"))
      assertEquals(names(s.query[W22Visit].where(v => !existsIn[W22Report](x => x.visit.col === v.ref))), Vector("a1", "a3", "b2", "c1"))
      // a self-correlation, the only path of its clause: the last visit of each session
      assertEquals(names(s.query[W22Visit].where(v => !existsIn[W22Visit](n => n.session.col === v.session.col && n.number.col > v.number.col))),
        Vector("a3", "b2", "c1"))
      // its direction, the outer path written first or second
      assertEquals(names(s.query[W22Visit].where(v => existsIn[W22Visit](n => n.session.col === v.session.col && n.number.col === v.number.col + 1))),
        Vector("a1", "a2", "b1"))
      assertEquals(names(s.query[W22Visit].where(v => existsIn[W22Visit](n => v.session.col === n.session.col && v.number.col + 1 === n.number.col))),
        Vector("a1", "a2", "b1"))
      // in a projection: the exits per page
      assertEquals(s.query[W22Visit].where(v => !existsIn[W22Visit](n => n.session.col === v.session.col && n.number.col > v.number.col))
        .select(v => tuple(v.path.col, count)).groupBy(_.path.col).orderBy(_.path.asc).list,
        Vector(("/a", 1L), ("/axb/2", 1L), ("/c", 1L)))
      // a self-join on a computed condition (G3): the next page
      assertEquals(s.query[W22Visit].joinWhere[W22Visit]((v, n) => n.session.col === v.session.col && n.number.col === v.number.col + 1)
        .select((v, n) => tuple(v.path.col, n.path.col, count)).groupBy((v, n) => v.path.col).groupBy((v, n) => n.path.col)
        .list.sorted, Vector(("/a", "/b", 1L), ("/a_x/1", "/axb/2", 1L), ("/b", "/c", 1L)))
      // literal text matches (G11): `_` and `%` match themselves
      assertEquals(names(s.query[W22Visit].where(_.path.startsWith("/a_x/"))), Vector("b1"))
      assertEquals(names(s.query[W22Visit].where(v => v.path.col.startsWith("/a"))), Vector("a1", "b1", "b2", "c1"))
      assertEquals(names(s.query[W22Visit].where(_.path.endsWith("/2"))), Vector("b2"))
      assertEquals(names(s.query[W22Visit].where(_.path.includesText("_"))), Vector("b1"))
      assertEquals(names(s.query[W22Visit].where(_.path.includesText("%"))), Vector())
      assertEquals(names(s.query[W22Visit].where(_.path.istartsWith("/A_X"))), Vector("b1"))
      // the root as a reference
      assertEquals(s.query[W22Visit].where(_.session === "c").select(v => v.ref).list.map(_.id),
        s.query[W22Visit].where(_.session === "c").list.map(v => Some(v.id.get)))

  private def dated(d: Database): Unit =
    visits(d)
    d.session:
      val s = Session.current
      // parts of an instant (UTC), a date and a date and time; eight columns (G1, G2)
      assertEquals(s.query[W22Visit].where(_.session === "a").orderBy(_.number.asc)
        .select(v => tuple(year(v.startedAt.col), month(v.startedAt.col), day(v.day.col), hour(v.at.col), minute(v.at.col),
          epochSeconds(v.startedAt.col), year(v.day.col), month(v.at.col))).list,
        Vector((2025, 12, 31, 23, 59, 1767225599L, 2025, 12), (2026, 1, 1, 0, 0, 1767225610L, 2026, 1),
          (2026, 2, 3, 4, 5, 1770091506L, 2026, 2)))
      // durations: the later of two times, one of them optional, NULL left out
      assertEquals(s.query[W22Visit].where(_.session === "a").orderBy(_.number.asc)
        .select(v => secondsBetween(v.startedAt.col, greatest(v.startedAt.col, v.endedAt.col))).list, Vector(0L, 60L, 0L))
      assertEquals(s.query[W22Visit].where(_.session === "a").orderBy(_.number.asc)
        .select(v => secondsBetween(least(v.startedAt.col, v.endedAt.col), v.startedAt.col)).list, Vector(0L, 0L, 1L))
      // a month's report: sums of a case, nothing summed as 0 (G5), distinct counts
      assertEquals(s.query[W22Visit]
        .select(v => tuple(year(v.day.col), month(v.day.col), coalesce(sum(when(v.session === "a", v.amount.col)), BigDecimal(0)),
          coalesce(sum(when(v.session === "z", v.amount.col)), BigDecimal(0)), countDistinct(when(v.number > 1, v.session.col)), count))
        .groupBy(v => year(v.day.col)).groupBy(v => month(v.day.col))
        .orderBy(v => year(v.day.col).desc).orderBy(v => month(v.day.col).desc).list,
        Vector((2026, 3, BigDecimal(0), BigDecimal(0), 0L, 1L), (2026, 2, BigDecimal(3), BigDecimal(0), 2L, 3L),
          (2026, 1, BigDecimal(2), BigDecimal(0), 1L, 1L), (2025, 12, BigDecimal(1), BigDecimal(0), 0L, 1L)))
      // nothing at all
      assertEquals(s.query[W22Visit].where(_.session === "z").select(v => coalesce(sum(v.amount.col), BigDecimal(0))).list,
        Vector(BigDecimal(0)))
      // ten columns
      val wide = s.query[W22Visit].where(_.session === "c").select(v => tuple(v.session.col, v.number.col, v.path.col,
        v.startedAt.col, v.endedAt.col, v.day.col, v.at.col, v.amount.col, year(v.day.col), v.ref)).list
      assertEquals(wide.map(w => (w._1, w._2, w._3, w._4, w._5, w._6, w._7, w._8, w._9)), Vector(("c", 1, "/a",
        Instant.parse("2026-03-01T12:00:00Z"), None, LocalDate.of(2026, 3, 1), LocalDateTime.of(2026, 3, 1, 12, 0), BigDecimal(6), 2026)))

  private def locale(l: String) = SessionScope(locale = Some(l))

  /** p1 in de, en and fr (fr not configured) with an English teaser, tags t1 and t2, lines x and y; p2 in de, tag t2;
    * p3 in en.
    */
  private def posts(d: Database): Unit =
    d.recreateSchema(model*)
    val (t1, t2) = d.session:
      val s = Session.current
      val tags = Seq("t1", "t2").map { n => val t = W22Tag(); t.slug.set(n); s.save(t); t }
      (tags(0), tags(1))
    def post(slug: String, texts: Seq[(String, String)], teaser: Option[(String, String)], tags: Seq[W22Tag], lines: Seq[String]) =
      val id = d.sessionIn(locale(texts.head._1)):
        val s = Session.current
        val p = W22Post(); p.slug.set(slug); p.title.set(texts.head._2)
        tags.foreach(t => p.tags.add(Ref.of(t)))
        lines.foreach { l => val x = W22Line(); x.label.set(l); p.lines.add(x) }
        s.save(p); p.id.get
      for (l, v) <- texts.tail do d.sessionIn(locale(l)) { val s = Session.current; val p = s.get[W22Post](id); p.title.set(v); s.save(p) }
      for (l, v) <- teaser do d.sessionIn(locale(l)) { val s = Session.current; val p = s.get[W22Post](id); p.teaser.set(Some(v)); s.save(p) }
    post("p1", Seq("de" -> "Hallo", "en" -> "Hello", "fr" -> "Bonjour"), Some("en" -> "Intro"), Seq(t1, t2), Seq("x", "y"))
    post("p2", Seq("de" -> "Nur deutsch"), None, Seq(t2), Nil)
    post("p3", Seq("en" -> "Media at /service/core/media/7_1"), None, Nil, Nil)

  private def languages(d: Database): Unit =
    posts(d)
    d.sessionIn(locale("de")):
      val s = Session.current
      def slugs(q: Query[W22Post]) = q.orderBy(_.slug.asc).list.map(_.slug.get)
      // the languages, an unconfigured one included (G6)
      assertEquals(s.query[W22Post].orderBy(_.slug.asc).select(p => tuple(p.slug.col, p.title.locales, p.teaser.locales)).list,
        Vector(("p1", Vector("de", "en", "fr"), Vector("en")), ("p2", Vector("de"), Vector()), ("p3", Vector("en"), Vector())))
      assertEquals(s.query[W22Post].where(_.slug === "p1").select(p => tuple(p.title.translations, p.teaser.translations)).list,
        Vector((Map("de" -> "Hallo", "en" -> "Hello", "fr" -> "Bonjour"), Map("en" -> Some("Intro")))))
      assertEquals(s.query[W22Post].where(_.slug === "p3").select(p => p.teaser.translations).list, Vector(Map.empty[String, Option[String]]))
      // a condition over every language
      assertEquals(slugs(s.query[W22Post].where(p => p.title.inSomeLocale(_ === "Bonjour"))), Vector("p1"))
      assertEquals(slugs(s.query[W22Post].where(p => p.title.inSomeLocale(_.includesText("/media/7_1")))), Vector("p3"))
      assertEquals(slugs(s.query[W22Post].where(p => p.title.inSomeLocale(_.includesText("/media/7x1")))), Vector())
      assertEquals(slugs(s.query[W22Post].where(p => p.title.inSomeLocale(_ ilike "%HALLO%"))), Vector("p1"))
      assertEquals(slugs(s.query[W22Post].where(p => !p.teaser.inSomeLocale(_.isNotNull))), Vector("p2", "p3"))
      // elements in a projection (G7): one row per link row or owned element; where keeps exists
      assertEquals(s.query[W22Post].select(p => tuple(p.slug.col, p.tags.each.get.slug.col)).list.sorted,
        Vector(("p1", "t1"), ("p1", "t2"), ("p2", "t2")))
      assertEquals(s.query[W22Post].select(p => tuple(p.tags.each.get.slug.col, count)).groupBy(p => p.tags.each.get.slug.col).list.sorted,
        Vector(("t1", 1L), ("t2", 2L)))
      assertEquals(s.query[W22Post].where(_.slug === "p1").select(p => tuple(p.slug.col, p.lines.each.label.col)).list.sorted,
        Vector(("p1", "x"), ("p1", "y")))
      assertEquals(s.query[W22Post].where(p => p.tags.includes(s.query[W22Tag].where(_.slug === "t1").one))
        .select(p => tuple(p.slug.col, p.tags.each.get.slug.col)).list.sorted, Vector(("p1", "t1"), ("p1", "t2")))
      val outside = intercept[MappingException](s.query[W22Post].where(p => p.lines.each.label === "x").select(_.slug.col).list)
      assert(outside.getMessage.contains("needs exists"), outside.getMessage)

  test("correlated subqueries, a self-join and literal text matches on PostgreSQL"):
    correlated(db)

  test("the same on SQLite"):
    sqlite("correlated")(correlated)

  test("dates, wide rows and coalesce of an aggregate on PostgreSQL"):
    dated(db)

  test("the same on SQLite"):
    sqlite("dated")(dated)

  test("the languages of a localized member and elements in a projection on PostgreSQL"):
    languages(new Database(source, locales = Seq("de", "en")))

  test("the same on SQLite"):
    sqlite("languages", Seq("de", "en"))(languages)

  test("trigram similarity on PostgreSQL; SQLite refuses it"):
    sql("create extension if not exists pg_trgm")
    val ldb = new Database(source, locales = Seq("de", "en"))
    posts(ldb)
    ldb.session:
      val s = Session.current
      assertEquals(s.query[W22Post].where(p => similarity(lower(p.slug.col), "p1") >= 0.3)
        .orderBy(p => similarity(p.slug.col, "p1").desc).list.map(_.slug.get), Vector("p1"))
      assertEquals(s.query[W22Post].select(p => similarity(p.slug.col, "p1")).orderBy(_.slug.asc).list.map(x => math.round(x * 10)),
        Vector(10L, 2L, 2L))
    sqlite("similarity", Seq("de", "en")) { d =>
      d.recreateSchema(model*)
      d.session:
        val e = intercept[MappingException](Session.current.query[W22Post].where(p => similarity(p.slug.col, "p1") > 0.1).list)
        assert(e.getMessage.contains("pg_trgm"), e.getMessage)
    }

  private def references(d: Database): Unit =
    visits(d)
    // the keys into a root's table, from the model (G10)
    val visit = d.referencesTo(Reflection.of[W22Visit], model*)
    assertEquals(visit.map(k => (k.root.name, k.table, k.cascade, k.tenantScoped)), Vector((Reflection.of[W22Report].name, "wp22_report", false, false)))
    val post = d.referencesTo(Reflection.of[W22Post], model*)
    assertEquals(post.map(_.cascade), Vector(true, true), "the owned list's and the link table's owner keys")
    assert(post.exists(_.table == "wp22_line"), post)
    val tag = d.referencesTo(Reflection.of[W22Tag], model*)
    assertEquals(tag.map(k => (k.root.name, k.cascade)), Vector((Reflection.of[W22Post].name, false)), "the link table's target key")
    assertEquals(d.referencesTo(Reflection.of[W22Line], model*), Vector())
    d.session:
      val s = Session.current
      val a = s.query[W22Visit].where(_.session === "a").orderBy(_.number.asc).list
      assertEquals(a.map(v => s.isReferenced(visit.head, v.id.get)), Vector(false, true, false))

  test("references to a root from the model, and a probe, on PostgreSQL"):
    references(db)

  test("the same on SQLite"):
    sqlite("references")(references)

  /** The probes a server needs without SQL text of its own: the database answers, and which tables it has. */
  private def probes(d: Database, backend: com.anjunar.scalaee.orm.ddl.DdlBackend): Unit =
    d.ping()
    d.recreateSchema(model*)
    val tables = new com.anjunar.scalaee.orm.ddl.DdlManager(d, backend).tables()
    assert(model.map(r => d.mappingOf(r).table).forall(tables), tables)

  test("ping and the tables, on PostgreSQL and SQLite"):
    probes(db, com.anjunar.scalaee.orm.ddl.DdlBackend.postgresql)
    sqlite("probes")(probes(_, Sqlite.ddl))
    // a database that cannot answer: the ping throws
    intercept[Throwable](new Database(new com.anjunar.scalaee.orm.jdbc.JdbcSource("jdbc:postgresql://127.0.0.1:1/none")).ping())

  test("the statements, for the report (docs/wp22/evidence/statements.txt)"):
    def statements(d: Database): Vector[(String, String)] =
      d.recreateSchema(model*)
      d.sessionIn(locale("de")):
        val s = Session.current
        Vector(
          "existsIn, a self-correlation" -> s.query[W22Visit]
            .where(v => !existsIn[W22Visit](n => n.session.col === v.session.col && n.number.col > v.number.col)).compiled.sql,
          "existsIn over another root, or" -> s.query[W22Visit]
            .where(v => v.path === "/a" || existsIn[W22Report](x => x.visit.col === v.ref && x.resolved === false)).compiled.sql,
          "elements in a projection" -> s.query[W22Post].select(p => tuple(p.slug.col, p.tags.each.get.slug.col, p.lines.each.label.col)).compiled.sql,
          "languages" -> s.query[W22Post].select(p => tuple(p.title.locales, p.title.translations)).compiled.sql,
          "inSomeLocale and includesText" -> s.query[W22Post].where(p => p.title.inSomeLocale(_.includesText("a_b"))).compiled.sql,
          "dates" -> s.query[W22Visit].select(v => tuple(year(v.startedAt.col), month(v.day.col), hour(v.at.col),
            secondsBetween(v.startedAt.col, greatest(v.startedAt.col, v.endedAt.col)))).compiled.sql
        )
    val pg   = statements(new Database(source, locales = Seq("de", "en")))
    val lite = sqlite("statements", Seq("de", "en"))(statements)
    val text = (pg.map((k, v) => s"PostgreSQL, $k:\n  $v\n") ++ lite.map((k, v) => s"SQLite, $k:\n  $v\n")).mkString("\n")
    java.nio.file.Files.writeString(java.nio.file.Paths.get("target", "wp22-statements.txt"), text)
    assert(pg.head._2.contains("not (exists (select 1 from"), pg.head._2)
