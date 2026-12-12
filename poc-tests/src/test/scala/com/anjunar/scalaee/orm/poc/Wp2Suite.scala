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
    // F-W18-6: no language at all, as I18nMigration.emptyObjects leaves a row Hibernate had no translation for: the
    // required member reads as the empty text, the optional one as None, in a load and in a query
    val none = notice(on, Seq("de" -> "leer"))
    val emptied = on.sessionIn(locale("de")) { Session.current.query[Notice].where(x => x.text === "leer").list.size }
    assertEquals(emptied, 1)
    locally:
      val c = on.source.lease()
      try c.query(s"update \"notice\" set \"text\" = '{}'${if on.dialect.name == "postgresql" then "::jsonb" else ""} " +
        s"where \"text\" ${if on.dialect.name == "postgresql" then "->> 'de'" else "->> '$.de'"} = 'leer'", Nil)
      finally c.release(false)
    assertEquals(read(on, none, "fr"), ("", None))
    on.sessionIn(locale("fr"))(assertEquals(Session.current.query[Notice].where(x => x.text === "").list.map(_.id.get), Vector(none)))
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

  /** F-C4-9: the editor after a save that wrote the members, not the editor: a new entity saved in the session's
    * language, an editor taken before that save, a second save, a loaded entity changed through its member.
    */
  private def afterSave(on: Database): Unit =
    val id = on.sessionIn(locale("de")):
      val s  = Session.current
      val n  = Notice()
      val t0 = s.translations(n) // before the save: the entity is new, nothing stored
      n.text.set("Neu")
      s.save(n)
      assert(s.translations(n) eq t0, "one editor per entity")
      assertEquals((t0.locales, t0.get("text", "de"), t0.texts("text")), (Vector("de"), Some("Neu"), Map("de" -> "Neu")))
      val n2 = Notice(); n2.text.set("Ohne Editor"); s.save(n2)
      assertEquals((s.translations(n2).locales, s.translations(n2).get("text", "de")), (Vector("de"), Some("Ohne Editor")))
      // an editor edit, then a second save of the member alone
      t0.set("text", "en", "New")
      s.save(n)
      assertEquals((t0.locales, t0.get("text", "en")), (Vector("de", "en"), Some("New")))
      n.text.set("Neuer")
      s.save(n)
      assertEquals((t0.locales, t0.get("text", "de"), t0.get("text", "en")), (Vector("de", "en"), Some("Neuer"), Some("New")))
      n.id.get
    // a loaded entity whose editor read the stored languages, then a change through the member and a save
    on.sessionIn(locale("en")):
      val s = Session.current
      val n = s.get[Notice](id)
      val t = s.translations(n)
      assertEquals(t.texts("text"), Map("de" -> "Neuer", "en" -> "New"))
      n.text.set("Newer")
      s.save(n)
      assertEquals(t.texts("text"), Map("de" -> "Neuer", "en" -> "Newer"))
      n.motto.set(Some("Motto"))
      s.save(n)
      assertEquals((t.locales, t.get("motto", "en")), (Vector("de", "en"), Some("Motto")))
    on.sessionIn(locale("de"))(assertEquals(Session.current.translations(Session.current.get[Notice](id)).texts("text"),
      Map("de" -> "Neuer", "en" -> "Newer"), "as stored"))

  test("PostgreSQL: F-C4-9, the editor after saves that wrote the members"):
    val ldb = new Database(source, locales = Seq("de", "en"))
    ldb.recreateSchema(model*)
    afterSave(ldb)

  test("SQLite: F-C4-9, the same"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp2_fc49.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try
      val sdb = new Database(lite, dialect = Sqlite.dialect, locales = Seq("de", "en"))
      sdb.recreateSchema(model*)
      afterSave(sdb)
    finally lite.close()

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
      // a named locale is a literal in the statement, so only a name is one (the security review's OR-1)
      for l <- Seq("", "de' or '1'='1", "de\\", "de\"", "de ch", "dé", "de;") do
        intercept[IllegalArgumentException](s.query[Notice].where(n => n.text.in(l) === "x").list)
      for l <- Seq("de-CH", "de_CH", "zh-Hant-TW", "es-419") do
        assertEquals(s.query[Notice].where(n => n.text.in(l) === "x").count, 0L)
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

  private def indexes(on: Database, src: com.anjunar.scalaee.orm.spi.ConnectionSource, backend: com.anjunar.scalaee.orm.ddl.DdlBackend): Unit =
    import com.anjunar.scalaee.orm.ddl.{DdlManager, MigrationStatus}
    def run(text: String) = { val c = src.lease(); try c.query(text, Nil) finally c.release(false) }
    def clean() = { run(on.dialect.dropTable("wp2_headline")); run(on.dialect.dropTable(DdlManager.History)) }
    val (v1, v2) = (Reflection.of[HeadlineV1], Reflection.of[HeadlineV2])
    assertEquals(on.schema(v2).table("wp2_headline").get.indexes.map(i => (i.name, i.columns)),
      Vector(("wp2_headline_title_de_idx", Vector("title ->> 'de'")), ("wp2_headline_title_en_idx", Vector("title ->> 'en'"))))
    assertEquals(on.schema(v1).table("wp2_headline").get.indexes, Vector.empty)
    clean()
    try
      val m = new DdlManager(on, backend)
      assertEquals(m.migrate(v1).status, MigrationStatus.Created)
      val plan = m.migrate(v2)
      assertEquals(plan.status, MigrationStatus.Migrated)
      assertEquals(plan.ops.map(_.describe).toSet, Set("create index wp2_headline_title_de_idx on wp2_headline", "create index wp2_headline_title_en_idx on wp2_headline"), plan.toString)
      assertEquals(m.drift(), Vector.empty, "the live check reads the expression keys back")
      assertEquals(m.migrate(v2).status, MigrationStatus.NoChange)
      on.sessionIn(locale("de")) { val h = HeadlineV2(); h.title.set("Hallo"); Session.current.save(h) }
      on.sessionIn(locale("en")):
        assertEquals(Session.current.query[HeadlineV2].where(h => h.title.in("de") === "Hallo").count, 1L)
      if backend eq com.anjunar.scalaee.orm.ddl.DdlBackend.postgresql then
        // the query's text for in("de") is the index's expression: the planner takes the index once scans are dear
        val c = src.lease()
        try
          c.query("select set_config('enable_seqscan', 'off', false)", Nil)
          val plan = c.query("""explain select r.id from wp2_headline r where (r."title" ->> 'de') = $1""", Seq("Hallo")).mkString("\n")
          assert(plan.contains("wp2_headline_title_de_idx"), plan)
        finally
          c.query("select set_config('enable_seqscan', 'on', false)", Nil)
          c.release(false)
      run("drop index \"wp2_headline_title_en_idx\"")
      assertEquals(m.drift(), Vector("wp2_headline: the index on (title ->> 'en') is missing"))
    finally clean()

  test("PostgreSQL: an index per locale on a localized member: derived, created by the DDL manager, checked live"):
    val ldb = new Database(source, locales = Seq("de", "en"))
    indexes(ldb, source, com.anjunar.scalaee.orm.ddl.DdlBackend.postgresql)

  test("SQLite: the same index per locale"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp2_index.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try indexes(new Database(lite, dialect = Sqlite.dialect, locales = Seq("de", "en")), lite, Sqlite.ddl)
    finally lite.close()

  private def move(on: Database, src: com.anjunar.scalaee.orm.spi.ConnectionSource, backend: com.anjunar.scalaee.orm.ddl.DdlBackend, postgres: Boolean): Unit =
    import com.anjunar.scalaee.orm.ddl.{DdlManager, I18nMigration, MigrationOptions, MigrationStatus}
    def run(text: String, params: String*) = { val c = src.lease(); try c.query(text, params) finally c.release(false) }
    def clean() = Seq("wp2_article_translation", "wp2_article", DdlManager.History).foreach(t => run(on.dialect.dropTable(t)))
    val (v1, v2) = (Reflection.of[ArticleV1], Reflection.of[ArticleV2])
    def in(tenant: String, l: String) = SessionScope(tenant = Some(tenant), locale = Some(l))
    clean()
    try
      val m = new DdlManager(on, backend)
      // revision 1 stands for the schema as Hibernate left it (an application adopts it): no localized columns
      assertEquals(m.migrate(v1).status, MigrationStatus.Created)
      def article(tenant: String, slug: String): String =
        on.sessionIn(in(tenant, "en")) { val a = ArticleV1(); a.slug.set(slug); Session.current.save(a); a.id.get.toString }
      val (one, two, three) = (article("a", "one"), article("a", "two"), article("b", "three"))
      val uuid = if postgres then "uuid" else "text"
      run(s"create table wp2_article_translation (page_id $uuid not null, locale text not null, title text, summary text, " +
        "row_version bigint not null default 0, tenant text not null, primary key (page_id, locale))")
      val p = (1 to 5).map(on.dialect.placeholder).mkString(", ")
      def tr(page: String, locale: String, tenant: String, title: String | Null, summary: String | Null) =
        run(s"insert into wp2_article_translation (page_id, locale, tenant, title, summary) values ($p)", page, locale, tenant, title, summary)
      tr(one, "de", "a", "Eins", "Kurz")
      tr(one, "en", "a", "One", null)
      tr(one, "it", "b", "Uno", null) // another tenant's row: not folded
      tr(two, "fr", "a", "Deux", null)
      val hook  = I18nMigration.fromHibernateI18n("wp2-article-i18n", "wp2_article", Seq("title" -> "title", "summary" -> "summary"),
        tenant = Some("tenant" -> "tenant"))
      val fills = I18nMigration.emptyObjects("wp2-article-empty", "wp2_article", "title")
      val options = MigrationOptions(backfills = fills, hooks = Seq(hook))
      // three has no title in any locale: its required member would read nothing, so the hook refuses and all rolls back
      val refused = intercept[IllegalStateException](m.migrate(options, v2))
      assert(refused.getMessage.contains("wp2_article.title is required, but 1 rows have no value"), refused.getMessage)
      assertEquals(m.history().size, 1)
      assertEquals(m.drift(), Vector.empty, "nothing of revision 2 stayed")
      tr(three, "en", "b", "Three", null)
      val plan = m.migrate(options, v2)
      assertEquals((plan.status, plan.revision, plan.steps), (MigrationStatus.Migrated, 2,
        Vector("backfill wp2-article-empty:title", "hook wp2-article-i18n")), plan.toString)
      def all(tenant: String, l: String) = on.sessionIn(in(tenant, l)):
        Session.current.query[ArticleV2].list.map(a => a.slug.get -> (a.title.get, a.summary.get)).sortBy(_._1)
      assertEquals(all("a", "de"), Vector("one" -> ("Eins", Some("Kurz")), "two" -> ("Deux", None)))
      assertEquals(all("a", "en"), Vector("one" -> ("One", Some("Kurz")), "two" -> ("Deux", None)))
      assertEquals(all("b", "en"), Vector("three" -> ("Three", None)))
      on.sessionIn(in("a", "en")):
        val s = Session.current
        val a = s.get[ArticleV2](UUID.fromString(one))
        assertEquals(s.translations(a).texts("title"), Map("de" -> "Eins", "en" -> "One"), "the other tenant's it row stays out")
        assertEquals(s.translations(a).texts("summary"), Map("de" -> "Kurz"))
        assertEquals(s.query[ArticleV2].where(x => x.title.missing("de")).count, 1L)
      assertEquals(m.drift(), Vector.empty)
      assertEquals(m.migrate(options, v2).status, MigrationStatus.NoChange, "recorded: not run again")
    finally clean()

  test("PostgreSQL: the move from hibernate-i18n: its translation rows folded into the localized columns by a hook"):
    move(new Database(source, locales = Seq("de", "en")), source, com.anjunar.scalaee.orm.ddl.DdlBackend.postgresql, postgres = true)

  test("SQLite: the same move"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp2_move.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try move(new Database(lite, dialect = Sqlite.dialect, locales = Seq("de", "en")), lite, Sqlite.ddl, postgres = false)
    finally lite.close()

  test("LocaleResolver: Accept-Language among the database's locales; SessionScopes.of; REST and CDI take it"):
    import LocaleResolver.acceptLanguage
    val supported = Seq("de", "en", "fr-CA")
    assertEquals(acceptLanguage("de-AT,de;q=0.9,en;q=0.8", supported), Some("de"), "the language where the tag is not supported")
    assertEquals(acceptLanguage("en;q=0.5, fr-CA", supported), Some("fr-CA"), "by weight, exact first")
    assertEquals(acceptLanguage("fr-FR", supported), Some("fr-CA"), "the language's supported locale")
    assertEquals(acceptLanguage("it, *;q=0.1", supported), None)
    assertEquals(acceptLanguage("de;q=0, en", supported), Some("en"), "q=0 is never")
    assertEquals(acceptLanguage(null, supported), None)
    assertEquals(acceptLanguage("pt-BR,pt", Nil), Some("pt-BR"), "no supported list: the client's first")
    assertEquals(SessionScopes.of(LocaleResolver.fixed("fr"), () => Some("t1")).current, SessionScope(Some("t1"), Some("fr")))
    // REST: OrmUnitOfWork with OrmRest.acceptLanguage
    import com.anjunar.scalaee.orm.rs.{OrmRest, OrmSessionBinder, OrmUnitOfWork}
    import com.anjunar.scalaee.rs.runtime.RestApplication
    import com.anjunar.scalaee.rs.runtime.memory.{InMemoryFloor, MemoryRequest}
    val ldb = new Database(source, locales = Seq("de", "en"))
    val app = RestApplication.builder.resources(Reflection.of[SessionLocale])
      .register(OrmUnitOfWork(ldb, OrmRest.acceptLanguage(ldb))).register(new OrmSessionBinder).build()
    val f = new InMemoryFloor(app)
    def get(headers: (String, String)*) = new String(f.call(MemoryRequest("GET", "/wp2/locale", headers*)).body, java.nio.charset.StandardCharsets.UTF_8)
    assertEquals(get("accept-language" -> "en-GB,de;q=0.5"), "en")
    assertEquals(get(), "de", "no header: the database's first")
    // CDI: a LocaleResolver bean where there is no SessionScopes bean
    import com.anjunar.scalaee.cdi.testkit.CdiTestKit
    import com.anjunar.scalaee.orm.cdi.{CurrentSession, OrmExtension}
    def described(name: String) = Reflection.registry.find("com.anjunar.scalaee.orm.poc." + name).get
    OrmDatabases.source = source
    RequestLocales.value = Some("fr")
    try
      CdiTestKit.of(described("OrmDatabases"), described("RequestLocales")).extensions(OrmExtension()).run { c =>
        assertEquals(c.inRequest(c.select[CurrentSession].get.get.scope.locale), Some("fr"))
      }
    finally RequestLocales.value = None
