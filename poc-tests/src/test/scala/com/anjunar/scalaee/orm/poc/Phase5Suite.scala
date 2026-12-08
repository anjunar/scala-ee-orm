package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.reflection.Reflection

/** Phase 5 (docs/phase5/report.md): tenants (8.1), localized text (8.2), single-table inheritance (3.5). */
class Phase5Suite extends LabSuite:

  private var ldb: Database = null // with the locales de, en

  override def beforeAll(): Unit =
    super.beforeAll()
    db.recreateSchema(Reflection.of[Writer], Reflection.of[Note], Reflection.of[Article], Reflection.of[Shape], Reflection.of[Form])
    ldb = new Database(source, locales = Seq("de", "en"))

  private def tenant(t: String) = SessionScope(tenant = Some(t))
  private def locale(l: String) = SessionScope(locale = Some(l))

  // ---- tenants (8.1) -------------------------------------------------------------------------------------------------

  private def note(t: String, title: String): (UUID, UUID) = db.sessionIn(tenant(t)):
    val s = Session.current
    val w = Writer(); w.name.set(s"$t writer"); s.save(w)
    val n = Note(); n.title.set(title); n.author.set(Ref.of(w))
    for i <- 1 to 2 do { val x = NoteItem(); x.text.set(s"$title $i"); n.items.add(x) }
    s.save(n)
    (n.id.get, w.id.get)

  test("tenants: the session's tenant is written and constrains loads, collections, queries and deletes"):
    val (a, _) = note("ta", "alpha")
    val (b, _) = note("tb", "beta")
    assertEquals(sql("select tenant from note where id = $1::uuid", a.toString), Vector("ta"))
    assertEquals(sql("select distinct tenant from note_item where note_id = $1::uuid", a.toString), Vector("ta"))
    db.sessionIn(tenant("ta")):
      val s = Session.current
      assertEquals(s.find[Note](b), None, "another tenant's root is not there")
      val n = s.get[Note](a)
      assertEquals(n.items.iterator.map(_.text.get).toList, List("alpha 1", "alpha 2"))
      assertEquals(n.author.get.get.name.get, "ta writer")
      assertEquals(s.query[Note].list.map(_.id.get).toSet.intersect(Set(a, b)), Set(a))
      assertEquals(s.query[Note].where(x => exists(x.items.each.text like "beta%")).count, 0L)
      assertEquals(s.query[Note].where(x => x.author.get.get.name === "ta writer").count, s.query[Note].count)
      assertEquals(s.deleteWhere[Note](x => x.title === "beta"), 0, "a bulk delete is the tenant's too")
      assertEquals(s.update[Note].set(x => x.title := "gamma").where(x => x.title === "beta").execute(), 0)
    db.sessionIn(tenant("tb")):
      val s = Session.current
      assertEquals(s.get[Note](b).title.get, "beta")
      assertEquals(s.findAll(Reflection.of[Note], Seq(a, b)).keySet, Set(b))

  test("tenants: no tenant, no statement; another tenant's root is stale; a reference across tenants is refused"):
    val (a, wa) = note("tc", "gamma")
    db.session:
      val s = Session.current
      val e = intercept[IllegalStateException](s.find[Note](a))
      assert(e.getMessage.contains("tenant"), e.getMessage)
    val loaded = db.sessionIn(tenant("tc"))(Session.current.get[Note](a))
    loaded.title.set("changed")
    db.sessionIn(tenant("td")):
      val s = Session.current
      // a root loaded under tc, saved under td: its guard finds no row of td (4.5)
      intercept[StaleAggregate](s.save(loaded))
      val n = Note(); n.title.set("foreign"); n.author.set(Ref.bound[Writer](wa, _ => throw new IllegalStateException))
      val f = intercept[DatabaseError](s.save(n))
      assertEquals(f.sqlState, "23503", "(tenant, author_id) has no row of td")
    assertEquals(sql("select title from note where id = $1::uuid", a.toString), Vector("gamma"))

  // ---- localized text (8.2) ------------------------------------------------------------------------------------------

  test("localized text: written in the session's locale, read with fallback, queried and bulk-updated per locale"):
    val id = ldb.sessionIn(locale("de")):
      val s = Session.current
      val x = Article(); x.title.set("Hallo"); x.summary.set(Some("kurz")); x.slug.set("hello"); s.save(x)
      x.id.get
    ldb.sessionIn(locale("en")):
      val s = Session.current
      val x = s.get[Article](id)
      assertEquals(x.title.get, "Hallo", "no English title yet: German, the first locale")
      x.title.set("Hello"); x.summary.set(None)
      s.save(x)
    assertEquals(sql("select title::text from article where id = $1::uuid", id.toString).head.nn.replace(" ", ""), """{"de":"Hallo","en":"Hello"}""")
    assertEquals(sql("select summary::text from article where id = $1::uuid", id.toString).head.nn.replace(" ", ""), """{"de":"kurz"}""")
    ldb.sessionIn(locale("de"))(assertEquals(Session.current.get[Article](id).title.get, "Hallo"))
    ldb.sessionIn(locale("fr"))(assertEquals(Session.current.get[Article](id).title.get, "Hello", "fr falls back to en (D-I3; 1.0 read de, the first locale)"))
    ldb.sessionIn(locale("en")):
      val s = Session.current
      assertEquals(s.get[Article](id).summary.get, Some("kurz"), "a removed key falls back too")
      assertEquals(s.query[Article].where(a => a.title === "Hello").count, 1L)
      assertEquals(s.update[Article].set(a => a.title := "Hi").where(a => a.slug === "hello").execute(), 1)
    ldb.sessionIn(locale("de")):
      val s = Session.current
      assertEquals(s.query[Article].where(a => a.title === "Hello").count, 0L)
      assertEquals(s.get[Article](id).title.get, "Hallo", "the bulk update changed en only")
    ldb.sessionIn(locale("en"))(assertEquals(Session.current.get[Article](id).title.get, "Hi"))

  // ---- single-table inheritance (3.5) --------------------------------------------------------------------------------

  test("inheritance: variants of a root share a table, load as their class, and save together"):
    val (c, q) = db.session:
      val s = Session.current
      val c = Circle(); c.label.set("c"); c.radius.set(2.0)
      val m = Mark(); m.note.set("on the circle"); c.marks.add(m)
      val q = Square(); q.label.set("q"); q.side.set(3.0); q.filled.set(true)
      assertEquals(s.saveAll(Seq[Shape](c, q)), 2)
      (c.id.get, q.id.get)
    assertEquals(sql("select kind from shape where id = $1::uuid", c.toString), Vector("Circle"))
    assertEquals(sql("select kind from shape where id = $1::uuid", q.toString), Vector("sq"))
    assertEquals(sql("select side::text from shape where id = $1::uuid", c.toString), Vector(null))
    db.session:
      val s = Session.current
      val shapes = s.query[Shape].where(x => x.label isIn Seq("c", "q")).list
      assertEquals(shapes.map(_.getClass.getSimpleName).toSet, Set("Circle", "Square"))
      assertEquals(s.find[Square](c), None, "a circle is not a square")
      val circle = s.get[Circle](c)
      assert(shapes.exists(_ eq circle), "one instance per row, whichever type asked")
      assertEquals(circle.marks.iterator.map(_.note.get).toList, List("on the circle"))
      assertEquals(s.query[Square].where(x => x.filled === true).list.map(_.id.get).filter(_ == q), Vector(q))
      assertEquals(s.query[Circle].where(x => x.label === "q").count, 0L, "the variant's discriminator")
      circle.radius.set(5.0)
      val changes = s.saveChanges(circle)
      assertEquals(changes.map(ch => (ch.entityType, ch.properties.map(_.property))), Vector(("Circle", Vector("radius"))))
    assertEquals(sql("select radius::text from shape where id = $1::uuid", c.toString), Vector("5"))

  test("inheritance: an owned hierarchy, references to a base and to a variant, and localized labels"):
    val (form, circle) = ldb.sessionIn(locale("de")):
      val s = Session.current
      val c = Circle(); c.label.set("ref"); s.save(c)
      val f = Form(); f.name.set("f"); f.main.set(Ref.of(c))
      val t = TextField(); t.label.set("Name"); t.value.set(Some("Ada"))
      val g = FlagField(); g.label.set("Aktiv"); g.checked.set(true); g.circle.set(Ref.of(c))
      f.fields.add(t); f.fields.add(g)
      s.save(f)
      (f.id.get, c.id.get)
    assertEquals(sql("select field_type from form_field where form_id = $1::uuid order by position", form.toString), Vector("text", "flag"))
    ldb.sessionIn(locale("en")):
      val s = Session.current
      val f = s.get[Form](form)
      val fields = f.fields.iterator.toList
      assertEquals(fields.map(_.getClass.getSimpleName), List("TextField", "FlagField"))
      assertEquals(fields.map(_.label.get), List("Name", "Aktiv"))
      val flag = fields(1).asInstanceOf[FlagField]
      assert(flag.circle.get.get eq f.main.get.get, "both references, one instance")
      fields(0).asInstanceOf[TextField].value.set(Some("Grace"))
      fields(1).label.set("Active")
      val t2 = TextField(); t2.label.set("City"); f.fields.add(t2)
      f.fields.removeAt(0)
      val changes = s.saveChanges(f)
      assertEquals(changes.map(ch => (ch.kind, ch.entityType)).toSet,
        Set((ChangeKind.Deleted, "TextField"), (ChangeKind.Updated, "FlagField"), (ChangeKind.Inserted, "TextField")))
    ldb.sessionIn(locale("de")):
      val f = Session.current.get[Form](form)
      assertEquals(f.fields.iterator.map(x => (x.getClass.getSimpleName, x.label.get)).toList, List(("FlagField", "Aktiv"), ("TextField", "City")))
    assertEquals(circle, ldb.session(Session.current.get[Form](form).main.get.id.get))

  test("inheritance: the schema has the discriminator, its check, and the variants' columns nullable"):
    val shape = db.schema(Reflection.of[Shape]).table("shape").get
    assertEquals(shape.column("kind").map(c => (c.sqlType, c.nullable)), Some(("text", false)))
    assertEquals(shape.column("radius").map(_.nullable), Some(true))
    assertEquals(shape.column("label").map(_.nullable), Some(false))
    assert(shape.constraints.exists(c => c.name == "shape_kind_check" && c.values.toSet == Set("Circle", "sq")), shape.constraints.mkString("\n"))
    val note = db.schema(Reflection.of[Writer], Reflection.of[Note]).table("note").get
    assert(note.constraints.exists(c => c.columns == Vector("tenant", "author_id")), note.constraints.mkString("\n"))
    assertEquals(db.schema(Reflection.of[Circle], Reflection.of[Square]).tables.map(_.name), Vector("shape", "mark"), "a variant stands for its base")
    val all  = db.schema(Reflection.of[Writer], Reflection.of[Note], Reflection.of[Article], Reflection.of[Shape], Reflection.of[Form])
    assertEquals(com.anjunar.scalaee.orm.schema.SchemaDiff(all, com.anjunar.scalaee.orm.schema.Catalog.read(source)), Vector.empty,
      "the catalogue reads back what was derived: composite keys, jsonb, the discriminator's check")
