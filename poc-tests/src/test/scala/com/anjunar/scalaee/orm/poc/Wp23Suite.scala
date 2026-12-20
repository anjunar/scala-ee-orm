package com.anjunar.scalaee.orm.poc

import java.time.Instant

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.property.path.{PathStep, PropertyPath}
import com.anjunar.scalaee.reflection.Reflection

/** WP23 (docs/wp23/report.md): conditions, orders and paths outside a query, from selectors instead of members' names:
  * `Pred.of`, `Sort.of`, `Sort.all`, `Paths.of` and `Paths.at`; on PostgreSQL and SQLite. The translation editor
  * names its members by selectors too.
  */
class Wp23Suite extends LabSuite:

  private val model = Seq(Reflection.of[W22Visit], Reflection.of[W22Report], Reflection.of[W22Tag], Reflection.of[W22Post])

  private def sqlite[A](name: String)(body: Database => A): A =
    val file = java.nio.file.Paths.get("target", "sqlite", s"orm_wp23_$name.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try body(new Database(lite, dialect = Sqlite.dialect))
    finally lite.close()

  /** Visits a1, a2, a3, b1, b2, c1; a2 and a3 have ended. */
  private def visits(d: Database): Unit =
    d.recreateSchema(model*)
    d.session:
      val s = Session.current
      def visit(session: String, number: Int, path: String, ended: Boolean): Unit =
        val v = W22Visit(); v.session.set(session); v.number.set(number); v.path.set(path)
        v.startedAt.set(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(number * 60L))
        v.endedAt.set(Option.when(ended)(Instant.parse("2026-01-02T00:00:00Z")))
        s.save(v)
      visit("a", 1, "/a", ended = false)
      visit("a", 2, "/b", ended = true)
      visit("a", 3, "/c", ended = true)
      visit("b", 1, "/a", ended = false)
      visit("b", 2, "/b", ended = false)
      visit("c", 1, "/a", ended = false)

  private def names(q: Query[W22Visit]): Vector[String] = q.list.map(v => v.session.get + v.number.get)

  private def outside(d: Database): Unit =
    visits(d)
    d.session:
      val s = Session.current
      val ordered = Sort.all[W22Visit](v => Seq(v.session.asc, v.number.asc))
      def sorted(q: Query[W22Visit]): Query[W22Visit] = ordered.foldLeft(q)(_.withSort(_))
      // a condition as a `where` lambda would be, added later
      val inA = Pred.of[W22Visit](_.session === "a")
      assertEquals(names(sorted(s.query[W22Visit].withPred(inA))), Vector("a1", "a2", "a3"))
      // conditions of their own lambdas, each a clause, beside a query's lambda
      val ended = Pred.of[W22Visit](_.endedAt.col.isNotNull)
      assertEquals(names(sorted(s.query[W22Visit].withPred(inA).withPred(ended).where(_.number > 2))), Vector("a3"))
      // an order key of its own and a default order of one lambda
      assertEquals(names(s.query[W22Visit].withSort(Sort.of[W22Visit](_.number.desc)).withSort(Sort.of[W22Visit](_.session.asc))),
        Vector("a3", "a2", "b2", "a1", "b1", "c1"))
      // paths at the root from selectors, typed by the member they name; two in one clause
      val number: Expr[Int] = Paths.of[W22Visit](_.number)
      val path: Expr[String] = Paths.of[W22Visit](_.path)
      assertEquals(names(sorted(s.query[W22Visit].withPred(number === 1 && path === "/a"))), Vector("a1", "b1", "c1"))
      assertEquals(names(sorted(s.query[W22Visit].withPred(Pred.Or(number > 2, path === "/b")))), Vector("a2", "a3", "b2"))
      // a path beside the lambda's paths of one clause
      assertEquals(names(sorted(s.query[W22Visit].where(v => v.session === "b" && number === 2))), Vector("b2"))
      // the paths of several selectors, as a search's sortable members, by the names a request uses
      val sortable = PropertyPath.all[W22Visit](_.session, _.number, _.startedAt)
        .map(p => p.steps.collect { case PathStep.Member(n) => n }.mkString(".") -> Paths.at(p)).toMap
      assertEquals(sortable.keySet, Set("session", "number", "startedAt"))
      assertEquals(names(s.query[W22Visit].withSort(Sort(sortable("startedAt"), ascending = false)).withSort(Sort(sortable("session"), ascending = true))),
        Vector("a3", "a2", "b2", "a1", "b1", "c1"))
      // a selector's path is the path a query's lambda captures
      assertEquals[Any, Any](PropertyPath[W22Visit](_.number), Paths.of[W22Visit](_.number) match { case Expr.Path(c) => c.path; case e => fail(s"$e") })
      // a bulk delete by a condition written outside
      s.deleteMatching[W22Visit](Pred.of[W22Visit](v => v.session === "c" || v.number === 3))
    d.session:
      val s = Session.current
      assertEquals(names(s.query[W22Visit].orderBy(_.session.asc).orderBy(_.number.asc)), Vector("a1", "a2", "b1", "b2"))

  test("conditions, orders and paths outside a query on PostgreSQL"):
    outside(db)

  test("the same on SQLite"):
    sqlite("outside")(outside)

  private def translations(d: Database): Unit =
    d.recreateSchema(Reflection.of[Notice])
    def in(l: String) = SessionScope(locale = Some(l))
    val id = d.sessionIn(in("de")):
      val n = Notice(); n.text.set("Hallo"); Session.current.save(n); n.id.get
    d.sessionIn(in("de")):
      val s = Session.current
      val n = s.get[Notice](id)
      val t = s.translations(n)
      t.set(_.text, "en", "Hello")
      t.set(_.motto, "it", "Motto it") // an optional member: its element
      val text: Option[String]  = t.get(_.text, "en")
      val motto: Option[String] = t.get(_.motto, "it")
      assertEquals((text, motto, t.get(_.text, "fr")), (Some("Hello"), Some("Motto it"), None))
      t.remove(_.text, "en")
      t.set(_.text, "fr", "Bonjour")
      assertEquals(t.texts(_.text), Map("de" -> "Hallo", "fr" -> "Bonjour"))
      assert(s.save(n))
    d.sessionIn(in("fr"))(assertEquals(Session.current.get[Notice](id).text.get, "Bonjour"))

  test("the translation editor names its members by selectors, on PostgreSQL"):
    translations(new Database(source, locales = Seq("de", "en")))

  test("the same on SQLite"):
    sqlite("translations")(d => translations(new Database(d.source, dialect = Sqlite.dialect, locales = Seq("de", "en"))))

  private def ownLocale(d: Database): Unit =
    d.recreateSchema(Reflection.of[Notice])
    def in(l: String) = SessionScope(locale = Some(l))
    val id = d.sessionIn(in("de")):
      val n = Notice(); n.text.set("Hallo"); n.motto.set(Some("Motto")); Session.current.save(n); n.id.get
    def stored: (Vector[String], Option[String], Option[String]) =
      val s = d.openSession(readOnly = true, in("en"))
      try
        val n = s.get[Notice](id)
        assertEquals((n.text.get, n.motto.get), ("Hallo", Some("Motto"))) // the member shows the fallback
        val t = s.translations(n)
        (t.locales, t.get(_.text, "en"), t.get(_.motto, "en"))
      finally s.close()
    assertEquals(stored, (Vector("de"), None, None))
    d.sessionIn(in("en")):
      val s = Session.current
      val n = s.get[Notice](id)
      n.text.set("Hallo") // through the member: no change
      assert(!s.save(n))
      val t = s.translations(n)
      t.set(_.text, "en", "Hallo")
      t.set(_.motto, "en", "Motto")
      t.remove(_.motto, "en")
      n.motto.set(Some("Motto")) // the removal is taken back, nothing was set
      assertEquals((t.locales, t.get(_.text, "en")), (Vector("de", "en"), Some("Hallo")))
      assert(s.save(n))
      t.set(_.text, "en", "Hallo")
      assert(!s.save(n)) // stored already
    assertEquals(stored, (Vector("de", "en"), Some("Hallo"), None))
    d.sessionIn(in("en")):
      val s = Session.current
      val n = s.get[Notice](id)
      s.translations(n).set(_.motto, "en", "Motto")
      n.motto.set(Some("Other")) // the member, set later, wins
      assert(s.save(n))
    d.sessionIn(in("en")):
      val t = Session.current.translations(Session.current.get[Notice](id))
      assertEquals((t.texts(_.motto), t.texts(_.text)), (Map("de" -> "Motto", "en" -> "Other"), Map("de" -> "Hallo", "en" -> "Hallo")))

  test("the session's own locale: the fallback is not its value, also read-only; set to the same text it is, on PostgreSQL"):
    ownLocale(new Database(source, locales = Seq("de", "en")))

  test("the same on SQLite, the own locale"):
    sqlite("ownlocale")(d => ownLocale(new Database(d.source, dialect = Sqlite.dialect, locales = Seq("de", "en"))))

  test("a member a selector misspells, or a value of another type, does not compile"):
    assert(compileErrors("Paths.of[W22Visit](_.numbr)").nonEmpty)
    assert(compileErrors("Pred.of[W22Visit](_.sessio === \"a\")").nonEmpty)
    assert(compileErrors("Sort.of[W22Visit](_.pth.asc)").nonEmpty)
    assert(compileErrors("val n: Expr[String] = Paths.of[W22Visit](_.number)").nonEmpty)
    assert(compileErrors("Paths.of[W22Visit](_.number) === \"one\"").nonEmpty)
    assert(compileErrors("(t: Translations[Notice]) => t.get(_.txt, \"en\")").nonEmpty)
    assert(compileErrors("(t: Translations[Notice]) => t.set(_.text, \"en\", 1)").nonEmpty)
