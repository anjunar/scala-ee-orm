package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP2 (docs/wp2/report.md): i18n in the ORM core, after `hibernate-i18n`, on PostgreSQL and SQLite. */
class Wp2Suite extends LabSuite:

  private def locale(l: String) = SessionScope(locale = Some(l))

  /** A notice written language by language: `texts` and `mottos` as (locale, value). */
  private def notice(on: Database, texts: Seq[(String, String)], mottos: Seq[(String, String)] = Nil): UUID =
    val id = on.sessionIn(locale(texts.headOption.orElse(mottos.headOption).get._1)):
      val n = Notice(); Session.current.save(n); n.id.get
    for (l, v) <- texts do on.sessionIn(locale(l)) { val s = Session.current; val n = s.get[Notice](id); n.text.set(v); s.save(n) }
    for (l, v) <- mottos do on.sessionIn(locale(l)) { val s = Session.current; val n = s.get[Notice](id); n.motto.set(Some(v)); s.save(n) }
    id

  private def read(on: Database, id: UUID, l: String): (String, Option[String]) =
    on.sessionIn(locale(l)) { val n = Session.current.get[Notice](id); (n.text.get, n.motto.get) }

  private def chain(on: Database): Unit =
    // de-AT: no step through de; en first
    val both = notice(on, Seq("de" -> "Hallo", "en" -> "Hello"))
    assertEquals(read(on, both, "de-AT")._1, "Hello", "de-AT -> en, the de text present but not read")
    assertEquals(read(on, both, "de")._1, "Hallo", "the exact locale first")
    // a value only in fr, read in de-AT
    val fr = notice(on, Seq("fr" -> "Bonjour"))
    assertEquals(read(on, fr, "de-AT")._1, "Bonjour", "the only language there is")
    // neither the locale nor en: the database's locales (de, en) before key order
    val zz = notice(on, Seq("zz" -> "Z", "de" -> "D"))
    assertEquals(read(on, zz, "fr")._1, "D")
    // neither en nor a database locale: key order
    val keys = notice(on, Seq("it" -> "Ciao", "fr" -> "Salut"))
    assertEquals(read(on, keys, "es")._1, "Salut", "fr before it")
    // the member's fallback before the database's locales and key order
    val m = notice(on, Seq("de" -> "x"), Seq("de" -> "Motto", "it" -> "Motto it", "fr" -> "Devise"))
    assertEquals(read(on, m, "es")._2, Some("Motto it"))
    assertEquals(read(on, m, "de")._2, Some("Motto"))
    // the class's fallback
    val p = on.sessionIn(locale("de")) { val x = Poster(); x.text.set("Plakat"); Session.current.save(x); x.id.get }
    on.sessionIn(locale("it")) { val s = Session.current; val x = s.get[Poster](p); x.text.set("Manifesto"); s.save(x) }
    on.sessionIn(locale("es"))(assertEquals(Session.current.get[Poster](p).text.get, "Manifesto"))
    // queries read with the same chain
    on.sessionIn(locale("de-AT")):
      val s = Session.current
      assertEquals(s.query[Notice].where(x => x.text === "Hello").list.map(_.id.get), Vector(both))
      assertEquals(s.query[Notice].where(x => x.text === "Bonjour").list.map(_.id.get), Vector(fr))

  private val model = Seq(Reflection.of[Notice], Reflection.of[Poster])

  test("PostgreSQL: the fallback chain (D-I3): the exact locale, en, the fallback, the database's locales, key order"):
    val ldb = new Database(source, locales = Seq("de", "en"))
    ldb.recreateSchema(model*)
    chain(ldb)

  test("SQLite: the same chain"):
    val dir = java.nio.file.Paths.get("target", "sqlite")
    java.nio.file.Files.createDirectories(dir)
    val file = dir.resolve("orm_wp2.db")
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try
      val sdb = new Database(lite, dialect = Sqlite.dialect, locales = Seq("de", "en"))
      sdb.recreateSchema(model*)
      chain(sdb)
    finally lite.close()

  private def types(on: Database): Unit =
    val id = on.sessionIn(locale("de")) { val g = Greeting(); g.tone.set(Tone.Formal); Session.current.save(g); g.id.get }
    on.sessionIn(locale("en")) { val s = Session.current; val g = s.get[Greeting](id); assertEquals(g.tone.get, Tone.Formal, "de only"); g.tone.set(Tone.Casual); g.fallback.set(Some(Tone.Formal)); s.save(g) }
    on.sessionIn(locale("de")) { val g = Session.current.get[Greeting](id); assertEquals((g.tone.get, g.fallback.get), (Tone.Formal, Some(Tone.Formal))) }
    on.sessionIn(locale("es")) { val g = Session.current.get[Greeting](id); assertEquals(g.tone.get, Tone.Casual) }
    on.sessionIn(locale("en")):
      val s = Session.current
      assertEquals(s.query[Greeting].where(x => x.tone === Tone.Casual).count, 1L)
      val g = s.get[Greeting](id); g.fallback.set(None); s.save(g)
    on.sessionIn(locale("en"))(assertEquals(Session.current.get[Greeting](id).fallback.get, None, "removed in en; de has none either"))

  test("PostgreSQL: localized members of any text type (D-I4): an enum, optional or not"):
    val ldb = new Database(source, locales = Seq("de", "en"))
    ldb.recreateSchema(Reflection.of[Greeting])
    types(ldb)

  test("SQLite: the same types"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp2_types.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try
      val sdb = new Database(lite, dialect = Sqlite.dialect, locales = Seq("de", "en"))
      sdb.recreateSchema(Reflection.of[Greeting])
      types(sdb)
    finally lite.close()

  test("ormValidate: @Localized on a member not stored as text is ORM008"):
    import com.anjunar.scalaee.orm.validator.OrmValidator
    assertEquals(OrmValidator.validate(Seq(Reflection.of[BadLocalized])).map(_.code), Vector("ORM008"))
    assertEquals(OrmValidator.validate(Seq(Reflection.of[Notice], Reflection.of[Poster], Reflection.of[Greeting])), Vector.empty)

  private def editor(on: Database, postgres: Boolean): Unit =
    val id = notice(on, Seq("de" -> "Hallo", "en" -> "Hello"), Seq("de" -> "Motto"))
    // an editor in de: other languages without touching the loaded state, written by the next save in one statement
    on.sessionIn(locale("de")):
      val s = Session.current
      val n = s.get[Notice](id)
      val t = s.translations(n)
      assertEquals((t.activeLocale, t.members, t.locales), ("de", Vector("text", "motto"), Vector("de", "en")))
      assertEquals((t.get("text", "en"), t.get("text", "fr"), t.get("motto", "en")), (Some("Hello"), None, None), "exact, no fallback")
      t.set("text", "fr", "Bonjour")
      t.set("motto", "it", Some("Motto it"))
      t.remove("text", "en")
      assertEquals(n.text.get, "Hallo", "the loaded member is untouched")
      assertEquals(t.texts("text"), Map("de" -> "Hallo", "fr" -> "Bonjour"))
      t.set("text", "de", "Grüß Gott") // the session's own locale: through the member
      assertEquals(n.text.get, "Grüß Gott")
      intercept[IllegalArgumentException](t.remove("text", "de"))
      intercept[IllegalArgumentException](t.get("slug", "de"))
      val before = s.statementCount
      assert(s.save(n))
      if postgres then assertEquals(s.statementCount - before, 1, "one statement") // SQLite: checked steps, one transaction
      assertEquals(t.texts("text"), Map("de" -> "Grüß Gott", "fr" -> "Bonjour"))
      assert(!s.save(n), "nothing pending after the save")
    assertEquals(read(on, id, "fr"), ("Bonjour", Some("Motto it")), "motto: no fr, no en, then its fallback it, written by the editor")
    assertEquals(read(on, id, "en")._1, "Grüß Gott", "en removed: the database's first locale")
    // an edit only through the editor saves too, and the version moves
    on.sessionIn(locale("en")):
      val s = Session.current
      val n = s.get[Notice](id)
      val v = n.version.get
      s.translations(n).set("text", "nl", "Hallo NL")
      assert(s.save(n))
      assertEquals(n.version.get, v + 1)
    // copyInactive: a draft takes the other languages; its own locale stays its own
    on.sessionIn(locale("de")):
      val s     = Session.current
      val n     = s.get[Notice](id)
      val draft = Notice(); draft.text.set("Entwurf")
      val t     = s.translations(draft)
      t.copyInactive(s.translations(n))
      s.save(draft)
      assertEquals(s.translations(draft).texts("text"), Map("de" -> "Entwurf", "fr" -> "Bonjour", "nl" -> "Hallo NL"))
    // an owned entity
    val leaflet = on.sessionIn(locale("de")):
      val s = Session.current
      val l = Leaflet(); val p = LeafletPage(); p.caption.set("Seite"); l.pages.add(p); s.save(l); l.id.get
    on.sessionIn(locale("de")):
      val s = Session.current
      val p = s.get[Leaflet](leaflet).pages.iterator.next()
      s.translations(p).set("caption", "en", "Page")
      assert(s.save(s.get[Leaflet](leaflet)))
    on.sessionIn(locale("en"))(assertEquals(Session.current.get[Leaflet](leaflet).pages.iterator.next().caption.get, "Page"))
    on.sessionIn(locale("de"))(assertEquals(Session.current.get[Leaflet](leaflet).pages.iterator.next().caption.get, "Seite"))

  test("PostgreSQL: the editor: exact locales, the session's through the member, one save, copyInactive, owned entities"):
    val ldb = new Database(source, locales = Seq("de", "en"))
    ldb.recreateSchema((model :+ Reflection.of[Leaflet])*)
    editor(ldb, postgres = true)

  test("SQLite: the editor"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp2_editor.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try
      val sdb = new Database(lite, dialect = Sqlite.dialect, locales = Seq("de", "en"))
      sdb.recreateSchema((model :+ Reflection.of[Leaflet])*)
      editor(sdb, postgres = false)
    finally lite.close()

  private def queries(on: Database): Unit =
    val both = notice(on, Seq("de" -> "Hallo", "en" -> "Hello"))
    val fr   = notice(on, Seq("fr" -> "Bonjour"))
    val de   = notice(on, Seq("de" -> "Nur deutsch"))
    on.sessionIn(locale("de-AT")):
      val s = Session.current
      inline def ids(inline p: Notice => Pred) = s.query[Notice].where(p).list.map(_.id.get).toSet
      assertEquals(ids(n => n.text.in("en") === "Hello"), Set(both))
      assertEquals(ids(n => n.text.in("de") === "Hello"), Set.empty[UUID], "exact: no fallback")
      assertEquals(ids(n => n.text.exact.isNotNull), Set.empty[UUID], "nothing is stored in de-AT itself")
      assertEquals(ids(n => n.text.defined("de")), Set(both, de))
      assertEquals(ids(n => n.text.missing("en")), Set(fr, de), "the missing English translations")
      assertEquals(ids(n => n.text.missing("en") && n.text.defined("fr")), Set(fr))
      assertEquals(s.query[Notice].where(n => n.text.defined("de")).orderBy(n => n.text.in("de").desc).list.map(_.id.get), Vector(de, both))
      intercept[MappingException](s.query[Notice].where(n => n.version.in("de") === 1L).list)
    on.sessionIn(locale("de")):
      assertEquals(Session.current.query[Notice].where(n => n.text.exact === "Nur deutsch").count, 1L)

  test("PostgreSQL: exact-locale terms and the missing translations"):
    val ldb = new Database(source, locales = Seq("de", "en"))
    ldb.recreateSchema(model*)
    queries(ldb)

  test("SQLite: the same terms"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp2_queries.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try
      val sdb = new Database(lite, dialect = Sqlite.dialect, locales = Seq("de", "en"))
      sdb.recreateSchema(model*)
      queries(sdb)
    finally lite.close()
