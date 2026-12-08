package com.anjunar.scalaee.orm.poc

import java.time.{LocalDateTime, LocalTime}

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP12 (docs/wp12/report.md): codecs, the converter SPI, JSON columns and ignored members, on PostgreSQL and SQLite. */
class Wp12Suite extends LabSuite:

  private val sample = Reflection.of[W12Sample]

  private def raw(src: ConnectionSource)(text: String): Vector[String | Null] =
    val c = src.lease()
    try c.query(text, Nil) finally c.release(false)

  test("the schema: the new column types, converters on their column type's, ignored members, refusals"):
    val t = db.schema(sample).table("wp12_sample").get
    def tpe(c: String) = t.column(c).map(_.sqlType).getOrElse(s"no column $c")
    assertEquals(Seq("at", "at_opt", "time", "amount", "bytes", "blob", "doc", "raw", "secret", "point", "note", "stamped", "times").map(tpe),
      Seq("timestamp without time zone", "timestamp without time zone", "time without time zone", "numeric", "bytea", "bytea",
        "jsonb", "jsonb", "text", "jsonb", "jsonb", "timestamp without time zone", "timestamp without time zone[]"))
    assertEquals(t.column("at_opt").map(_.nullable), Some(true))
    assertEquals(t.column("secret_opt").map(_.nullable), Some(true))
    assertEquals(t.column("stamped").flatMap(_.default), Some("now()"))
    assert(!t.columns.exists(c => Set("cache", "scratch", "label")(c.name)), t.columns.map(_.name).toString)
    val bad = intercept[MappingException](db.mappingOf(Reflection.of[BadW12Convert]))
    assert(bad.getMessage.contains("the converter W12Secret takes"), bad.getMessage)
    val json = intercept[MappingException](db.mappingOf(Reflection.of[BadW12Json]))
    assert(json.getMessage.contains("@JsonColumn is for a String member"), json.getMessage)
    import com.anjunar.scalaee.orm.validator.OrmValidator
    assertEquals(OrmValidator.validate(Seq(sample)), Vector.empty)

  private def roundTrip(on: Database, src: ConnectionSource): Unit =
    val q = raw(src)
    on.recreateSchema(sample)
    val when  = LocalDateTime.of(2026, 12, 8, 9, 30, 15, 123456000)
    val bytes = Array[Byte](0, 1, 127, -128, -1)
    def in(l: String) = SessionScope(locale = Some(l))
    val id = on.sessionIn(in("de")):
      val s = W12Sample()
      s.name.set("a"); s.at.set(when); s.atOpt.set(Some(when.plusDays(1))); s.time.set(LocalTime.of(23, 59, 58, 500000000))
      s.amount.set(new java.math.BigDecimal("12345678901234567890.123456789")); s.bytes.set(bytes)
      s.doc.set(Json.parse("""{"a":[1,2,{"b":null}],"c":"x"}""")); s.raw.set("""{"k": "v"}""")
      s.secret.set("open sesame"); s.point.set(W12Point(3, -4)); s.note.set(W12Note("Hallo"))
      s.times.addAll(Seq(when, when.minusYears(1))); s.cache = "kept in memory"; s.scratch.set("not stored")
      Session.current.save(s)
      assert(s.stamped.get.getYear >= 2026, s.stamped.get.toString)
      s.id.get
    // the stored forms: a converter's, bytea's hex
    assertEquals(q("select secret from wp12_sample").head, "enc:emases nepo")
    assert(String.valueOf(q("select note from wp12_sample").head).contains("note:Hallo"))
    on.sessionIn(in("de")):
      val s = Session.current.get[W12Sample](id)
      assertEquals(s.at.get, when)
      assertEquals(s.atOpt.get, Some(when.plusDays(1)))
      assertEquals(s.time.get, LocalTime.of(23, 59, 58, 500000000))
      assertEquals(s.amount.get, new java.math.BigDecimal("12345678901234567890.123456789"))
      assertEquals(s.bytes.get.toSeq, bytes.toSeq)
      assertEquals(s.blob.get, None)
      assertEquals(s.doc.get, Json.parse("""{"a":[1,2,{"b":null}],"c":"x"}"""))
      assertEquals(Json.parse(s.raw.get), Json.parse("""{"k":"v"}"""))
      assertEquals((s.secret.get, s.secretOpt.get), ("open sesame", None))
      assertEquals(s.point.get, W12Point(3, -4))
      assertEquals(s.note.get, W12Note("Hallo"))
      assertEquals(s.times.snapshot, Vector(when, when.minusYears(1)))
      assertEquals((s.cache, s.scratch.get), ("", ""), "left alone: not stored, not read")
      assertEquals(s.label, s"a at $when")
      // nothing changed: nothing sent
      assert(!Session.current.save(s))
      // a change of each kind is seen and written
      s.blob.set(Some(Array[Byte](9, 8))); s.secretOpt.set(Some("x")); s.point.set(W12Point(1, 1)); s.at.set(when.plusHours(1))
      s.bytes.set(Array[Byte](0, 1, 127, -128, -1)) // an equal array: no change
      val ch = Session.current.saveChanges(s)
      assertEquals(ch.head.properties.map(_.property).sorted, Vector("at", "blob", "point", "secretOpt"))
      s.cache = "changed"
      assert(!Session.current.save(s), "an ignored member is no change")
    on.sessionIn(in("en")):
      val s = Session.current
      val x = s.get[W12Sample](id)
      assertEquals(x.blob.get.map(_.toSeq), Some(Seq[Byte](9, 8)))
      assertEquals(x.note.get, W12Note("Hallo"), "the fallback chain over the converter's text")
      x.note.set(W12Note("Hello")); s.save(x)
      assertEquals(s.translations(x).texts("note").toVector.sorted, Vector("de" -> "note:Hallo", "en" -> "note:Hello"))
      // queries compare the stored forms
      def n(qr: Query[W12Sample]) = qr.count
      assertEquals(n(s.query[W12Sample].where(_.at === when.plusHours(1))), 1L)
      assertEquals(n(s.query[W12Sample].where(_.at > when.plusHours(2))), 0L)
      assertEquals(n(s.query[W12Sample].where(_.time >= LocalTime.of(23, 0))), 1L)
      assertEquals(n(s.query[W12Sample].where(_.amount === new java.math.BigDecimal("12345678901234567890.123456789"))), 1L)
      assertEquals(n(s.query[W12Sample].where(_.bytes === bytes)), 1L)
      assertEquals(n(s.query[W12Sample].where(_.secret === "open sesame")), 1L)
      assertEquals(n(s.query[W12Sample].where(_.secretOpt.isEmpty)), 0L)

  test("PostgreSQL: round trips of every new codec, converters, JSON, ignored members"):
    roundTrip(db, source)
    import com.anjunar.scalaee.orm.schema.{Catalog, SchemaDiff}
    assertEquals(SchemaDiff(db.schema(sample), Catalog.read(source)), Vector.empty, "the catalogue reads the new types back")

  test("SQLite: the same round trips"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp12.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try roundTrip(new Database(lite, dialect = Sqlite.dialect), lite)
    finally lite.close()

  test("the DDL manager creates and checks the new types on both databases"):
    import com.anjunar.scalaee.orm.ddl.{DdlBackend, DdlManager, MigrationStatus}
    def check(on: Database, src: ConnectionSource, backend: DdlBackend): Unit =
      def run(text: String) = { val c = src.lease(); try c.query(text, Nil) finally c.release(false) }
      def clean() = { run(on.dialect.dropTable("wp12_sample")); run(on.dialect.dropTable(DdlManager.History)) }
      clean()
      try
        val m = new DdlManager(on, backend)
        assertEquals(m.migrate(sample).status, MigrationStatus.Created)
        assertEquals(m.drift(), Vector.empty)
        assertEquals(m.migrate(sample).status, MigrationStatus.NoChange)
      finally clean()
    check(db, source, DdlBackend.postgresql)
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp12_ddl.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try check(new Database(lite, dialect = Sqlite.dialect), lite, Sqlite.ddl)
    finally lite.close()