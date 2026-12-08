package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP12b (docs/wp12b/report.md): `Deferred[T]`, columns no load selects, read on access, on PostgreSQL and SQLite. */
class Wp12bSuite extends LabSuite:

  private val media = Reflection.of[W12bMedia]

  private def raw(src: ConnectionSource)(text: String): Vector[String | Null] =
    val c = src.lease()
    try c.query(text, Nil) finally c.release(false)

  private def onSqlite(name: String)(body: (Database, ConnectionSource) => Unit): Unit =
    val file = java.nio.file.Paths.get("target", "sqlite", s"orm_wp12b_$name.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try body(new Database(lite, dialect = Sqlite.dialect), lite)
    finally lite.close()

  private val bytes  = Array.tabulate[Byte](256)(_.toByte)
  private val bytes2 = Array.tabulate[Byte](64)(i => (255 - i).toByte)

  test("the schema: a deferred member is its value's column; the loads never select it; refusals"):
    val s = db.schema(media)
    val t = s.table("wp12b_media").get
    assertEquals(Seq("data", "preview", "text").map(c => t.column(c).map(x => (x.sqlType, x.nullable))),
      Seq(Some(("bytea", false)), Some(("bytea", true)), Some(("text", false))))
    assertEquals(s.table("wp12b_part").get.column("blob").map(_.sqlType), Some("bytea"))
    for on <- Seq(db, new Database(source, dialect = Sqlite.dialect)) do
      val st = on.statements(on.mappingOf(media))
      for text <- Seq(st.loadRoots, st.rootRow, st.loadCollection(on.mappingOf(media).collections.head)) do
        assert(!text.contains("\"data\"") && !text.contains("\"text\"") && !text.contains("\"blob\""), text)
      for text <- Seq(st.loadRoots, st.rootRow) do assert(text.contains("\"preview\" is null"), text)
    val loc = intercept[MappingException](db.mappingOf(Reflection.of[BadW12bLocalized]))
    assert(loc.getMessage.contains("a deferred value is neither @Localized"), loc.getMessage)
    val arr = intercept[MappingException](db.mappingOf(Reflection.of[BadW12bArray]))
    assert(arr.getMessage.contains("no array element type"), arr.getMessage)

  private def lifecycle(on: Database, src: ConnectionSource): Unit =
    val q = raw(src)
    on.recreateSchema(media)
    val pg = !(on.dialect eq Sqlite.dialect)
    val stored256 = if pg then "256" else "514" // SQLite keeps the hex text (WP12)
    val id = on.session:
      val s = Session.current
      val m = W12bMedia(); m.name.set("photo"); m.data.set(Deferred.of(bytes)); m.preview.set(Some(Deferred.of(bytes2)))
      m.text.set(Deferred.of("long " * 1000))
      val p = W12bPart(); p.label.set("p"); p.blob.set(Deferred.of(bytes2)); m.parts.add(p)
      val n0 = s.statementCount
      s.save(m)
      if pg then assertEquals(s.statementCount - n0, 1)
      m.id.get
    assertEquals(q(s"select length(data) from wp12b_media").head, stored256)

    // a load leaves the values in the database; the first access reads one, once
    on.session:
      val s  = Session.current
      val m  = s.get[W12bMedia](id)
      val d  = m.data.get
      assert(!d.isLoaded)
      val n0 = s.statementCount
      assertEquals(d.get.toSeq, bytes.toSeq)
      assertEquals(s.statementCount - n0, 1)
      assertEquals(m.data.get.get.toSeq, bytes.toSeq)
      assertEquals(s.statementCount - n0, 1, "read once")
      assert(m.data.get.isLoaded)
      assertEquals(m.preview.get.map(_.get.toSeq), Some(bytes2.toSeq))
      assertEquals(m.text.get.get.length, 5000)
      assertEquals(m.parts(0).blob.get.get.toSeq, bytes2.toSeq)
      assert(!s.save(m), "a value read is no change")
      // a list of media reads none of them
      val n1 = s.statementCount
      val all = s.query[W12bMedia].list
      assertEquals(s.statementCount - n1, 1)
      assert(all.head eq m)

    // a change of another member leaves the deferred columns alone, read or not
    on.session:
      val s = Session.current
      val m = s.get[W12bMedia](id)
      m.name.set("renamed")
      assertEquals(s.saveChanges(m).flatMap(_.properties.map(_.property)), Vector("name"))
    assertEquals(q(s"select length(data) from wp12b_media").head, stored256)

    // a new value is written; the record shows the old one as null where it was not read
    on.session:
      val s = Session.current
      val m = s.get[W12bMedia](id)
      m.data.set(Deferred.of(bytes2))
      m.preview.set(None)
      val ch = s.saveChanges(m).head.properties
      assertEquals(ch.map(_.property), Vector("data", "preview"))
      assertEquals(ch.head.before, Json.Null)
      assertEquals(ch.head.after, Json.Str(Bytes.hex(bytes2)))
      assert(!s.save(m), "saved once")
    on.session:
      val s = Session.current
      val m = s.get[W12bMedia](id)
      val n0 = s.statementCount
      assertEquals(m.preview.get, None)
      assertEquals(s.statementCount - n0, 0, "a NULL needs no statement")
      assertEquals(m.data.get.get.toSeq, bytes2.toSeq)

    // a stored value given to a new row is read and written
    val copy = on.session:
      val s = Session.current
      val m = s.get[W12bMedia](id)
      val c = W12bMedia(); c.name.set("copy"); c.data.set(m.data.get); c.text.set(m.text.get)
      s.save(c)
      c.id.get
    on.session:
      val c = Session.current.get[W12bMedia](copy)
      assertEquals(c.data.get.get.toSeq, bytes2.toSeq)
      assertEquals(c.text.get.get.length, 5000)

    // after its session a value not read cannot be read
    val late = on.session(Session.current.get[W12bMedia](id).data.get)
    intercept[NotLoaded](late.get)
    // nor inside Property.batch (Q-O13)
    on.session:
      val m = Session.current.get[W12bMedia](id)
      intercept[LoadInBatch](com.anjunar.scalaee.property.Property.batch(m.data.get.get))

  test("PostgreSQL: deferred values read on access, written when set, never by a change of another member"):
    lifecycle(db, source)

  test("SQLite: the same deferred values"):
    onSqlite("lifecycle")(lifecycle)

  test("the DDL manager creates the deferred columns and finds no drift on both databases"):
    import com.anjunar.scalaee.orm.ddl.{DdlBackend, DdlManager, MigrationStatus}
    def check(on: Database, src: ConnectionSource, backend: DdlBackend): Unit =
      def run(text: String) = { val c = src.lease(); try c.query(text, Nil) finally c.release(false) }
      def clean() = for t <- Seq("wp12b_part", "wp12b_media", DdlManager.History) do run(on.dialect.dropTable(t))
      clean()
      try
        val m = new DdlManager(on, backend)
        assertEquals(m.migrate(media).status, MigrationStatus.Created)
        assertEquals(m.drift(), Vector.empty)
        assertEquals(m.migrate(media).status, MigrationStatus.NoChange)
      finally clean()
    check(db, source, DdlBackend.postgresql)
    onSqlite("ddl")((on, src) => check(on, src, Sqlite.ddl))