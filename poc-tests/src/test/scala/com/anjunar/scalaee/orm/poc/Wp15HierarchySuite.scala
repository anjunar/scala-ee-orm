package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP15 (D-S5, F-UP9): `isA` and `as` on a root hierarchy (`Shape`) and on an owned one (`Form.fields`), and their
  * refusals; on PostgreSQL and SQLite.
  */
class Wp15HierarchySuite extends LabSuite:

  private def checks(d: Database): Unit =
    d.recreateSchema(Reflection.of[Shape], Reflection.of[Form])
    d.session:
      val s = Session.current
      val c = Circle(); c.label.set("c"); c.radius.set(2.0)
      val q = Square(); q.label.set("q"); q.side.set(3.0)
      val r = Square(); r.label.set("r"); r.side.set(1.0)
      s.saveAll(Seq[Shape](c, q, r))
      def form(name: String, fields: Field*) =
        val f = Form(); f.name.set(name); fields.foreach(f.fields.add); s.save(f)
      def flag(on: Boolean) = { val x = FlagField(); x.checked.set(on); x }
      def text(v: String)   = { val x = TextField(); x.value.set(Some(v)); x }
      form("flags", flag(true), text("a"))
      form("texts", text("b"))
      form("off", flag(false))
    d.session:
      val s = Session.current
      def shapes(q: Query[Shape]) = q.orderBy(_.label.asc).list.map(_.label.get)
      def forms(q: Query[Form])   = q.orderBy(_.name.asc).list.map(_.name.get)
      // a root hierarchy
      assertEquals(shapes(s.query[Shape].where(_.isA[Square])), Vector("q", "r"))
      assertEquals(shapes(s.query[Shape].where(x => x.isA[Circle] || x.label === "r")), Vector("c", "r"))
      assertEquals(shapes(s.query[Shape].where(_.as[Square](_.side > 2.0))), Vector("q"))
      assertEquals(shapes(s.query[Shape].where(x => !x.isA[Square])), Vector("c"))
      // an owned hierarchy, through each
      assertEquals(forms(s.query[Form].where(f => exists(f.fields.each.isA[FlagField]))), Vector("flags", "off"))
      assertEquals(forms(s.query[Form].where(f => exists(f.fields.each.as[FlagField](_.checked === true)))), Vector("flags"))
      assertEquals(forms(s.query[Form].where(f => exists(f.fields.each.isA[TextField]) && !exists(f.fields.each.isA[FlagField]))), Vector("texts"))
      // refusals: no hierarchy
      val e = intercept[MappingException](s.query[Order].where(o => exists(o.lines.each.isA[OrderLine])).list)
      assert(e.getMessage.contains("is not in a single-table hierarchy"), e.getMessage)

  test("isA and as on PostgreSQL"):
    checks(new Database(source, locales = Seq("en"))) // Field.label is localized

  test("the same on SQLite"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp15h.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try checks(new Database(lite, dialect = Sqlite.dialect, locales = Seq("en"))) finally lite.close()