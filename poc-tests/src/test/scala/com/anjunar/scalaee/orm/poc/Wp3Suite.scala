package com.anjunar.scalaee.orm.poc

import java.time.Instant

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP3 (P1-F4, phase 5's limits): `@Generated` on owned entities and on variants, owned collections of a variant. On
  * PostgreSQL and SQLite.
  */
class Wp3Suite extends LabSuite:

  private def note(l: String): W3Note = { val n = new W3Note; n.label.set(l); n }
  private def item(q: String): W3Item = { val i = new W3Item; i.q.set(q); i }

  private def check(db: Database, writeSteps: Int): Unit =
    db.recreateSchema(Reflection.of[W3Pad], Reflection.of[W3Section])
    // @Generated on an owned entity: answered by the write itself (no further statement), the snapshot taken again
    val padId = db.session:
      val s = Session.current
      val p = new W3Pad
      p.name.set("p")
      p.notes.add(note("a")); p.notes.add(note("b"))
      val before = s.statementCount
      s.save(p)
      assertEquals(s.statementCount - before, writeSteps, "the write answers the generated values")
      assert(p.notes.snapshot.forall(_.created.get != Instant.EPOCH), p.notes.snapshot.map(_.created.get).toString)
      assertEquals(s.pendingChanges(p), Vector.empty, "the snapshot holds the generated values")
      val again = s.statementCount
      p.name.set("p2"); s.save(p)
      assertEquals(s.statementCount - again, 1, "an update of the root alone")
      p.id.get
    val created = db.session:
      val p = Session.current.get[W3Pad](padId)
      val c = p.notes.snapshot.map(n => n.label.get -> n.created.get).toMap
      assert(c.values.forall(_ != Instant.EPOCH))
      p.notes.add(note("c"))
      Session.current.save(p)
      assert(p.notes.snapshot.find(_.label.get == "c").get.created.get != Instant.EPOCH)
      c
    db.session:
      val p = Session.current.get[W3Pad](padId)
      assertEquals(p.notes.snapshot.filter(n => created.contains(n.label.get)).map(n => n.label.get -> n.created.get).toMap, created,
        "the read-back values are the stored ones")
    // a variant's own @Generated member and its own owned list; another variant with its own set
    val (faqId, textId) = db.session:
      val s = Session.current
      val f = new W3Faq
      f.title.set("faq"); f.items.add(item("a")); f.items.add(item("b"))
      val t = new W3Text
      t.title.set("text"); t.body.set("x")
      val tag = new W3Tag; tag.name.set("t1"); t.tags.add(tag)
      s.saveAll(Seq[W3Section](f, t))
      assert(f.stamped.get != Instant.EPOCH, "the variant's generated member")
      assert(f.items.snapshot.forall(_.created.get != Instant.EPOCH))
      (f.id.get, t.id.get)
    db.session:
      val s = Session.current
      val f = s.get[W3Section](faqId).asInstanceOf[W3Faq]

      assertEquals(f.items.snapshot.map(_.q.get), Vector("a", "b"))
      f.items.removeAt(0); f.items.add(item("c"))
      s.save(f)
      val t = s.get[W3Section](textId).asInstanceOf[W3Text]
      assertEquals(t.tags.snapshot.map(_.name.get).toVector, Vector("t1"))
      assertEquals(s.query[W3Section].where(x => x.as[W3Faq](g => exists(g.items.each.q === "c"))).list.map(_.id.get), Vector(faqId))
    db.session:
      val s = Session.current
      val f = s.get[W3Faq](faqId)
      assertEquals(f.items.snapshot.map(_.q.get), Vector("b", "c"))
      s.delete(f)
      s.delete(s.get[W3Text](textId))
    db.session:
      assertEquals(Session.current.rows(sql"select count(*) as n from w3_item".from[W3Section]).size, 1)

  test("@Generated below the root and on variants, a variant's own collections, on PostgreSQL"):
    check(db, 1)

  test("the same on SQLite"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp3.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try check(new Database(lite, dialect = Sqlite.dialect), 2) // the roots, the notes
    finally lite.close()