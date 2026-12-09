package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.property.resolution.PropertyResolver
import com.anjunar.scalaee.reflection.Reflection

/** F-C4-6: `@ListIndex`, an element's read-only index in its owned list, set on load and before each save; `AfterLoad`
  * of an element runs once its list is filled. On PostgreSQL and SQLite.
  */
class W46Suite extends LabSuite:

  private def check(db: Database): Unit =
    db.recreateSchema(Reflection.of[W46Deck])
    def titles(s: W46Deck)  = s.slides.snapshot.map(x => s"${x.title.get}@${x.position.get}")
    def reload(id: java.util.UUID) = db.session:
      val d = Session.current.get[W46Deck](id)
      W46Log.calls.clear()
      titles(d)
    val id = db.session:
      val d = new W46Deck
      for t <- Seq("a", "b", "c") do
        val s = new W46Slide
        s.title.set(t)
        d.slides.add(s)
      assertEquals(d.slides.snapshot.map(_.position.get), Vector(-1, -1, -1), "not set before the save")
      Session.current.save(d)
      assertEquals(titles(d), Vector("a@0", "b@1", "c@2"), "set before the save")
      d.id.get
    assertEquals(reload(id), Vector("a@0", "b@1", "c@2"), "on load")
    assertEquals(W46Log.calls.toVector, Vector("a@0/3", "b@1/3", "c@2/3"), "AfterLoad sees its index and the filled list")
    // reorder, insert, remove
    db.session:
      val d = Session.current.get[W46Deck](id)
      val xs = d.slides.snapshot
      val n = new W46Slide
      n.title.set("n")
      d.slides.setAll(Vector(xs(2), n, xs(0))) // c, n, a; b removed
      Session.current.save(d)
      assertEquals(titles(d), Vector("c@0", "n@1", "a@2"), "set before the save")
    assertEquals(reload(id), Vector("c@0", "n@1", "a@2"), "after reorder, insert, remove")
    db.session:
      val d = Session.current.get[W46Deck](id)
      d.slides.removeAt(0)
      Session.current.save(d)
    assertEquals(reload(id), Vector("n@0", "a@1"), "after a remove at the front")

  test("PostgreSQL: the index on load, before each save, after reorder, insert and remove"):
    check(db)

  test("SQLite: the same"):
    val file = java.nio.file.Paths.get("target", "sqlite", "w46.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val src = SqliteJdbcSource.file(file)
    try check(new Database(src, dialect = Sqlite.dialect)) finally src.close()

  test("no column of its own, read-only to every consumer, refused where it does not fit"):
    val m = db.mapping.of(Reflection.of[W46Slide])
    assert(!m.columns.exists(_.name == "position"), m.columns.map(_.name).toString)
    val p = new PropertyResolver().resolve(Reflection.of[W46Slide]).properties.find(_.name == "position").get
    assert(!p.isWritable, p.describe)
    def refused(d: com.anjunar.scalaee.reflection.ClassDescriptor[?]): String =
      intercept[MappingException](new Database(source).mapping.of(d).tree).getMessage
    assert(refused(Reflection.of[BadW46Bag]).contains("which is no list"), refused(Reflection.of[BadW46Bag]))
    assert(refused(Reflection.of[BadW46Writable]).contains("@ListIndex is a ReadOnlyProperty[Int]"), refused(Reflection.of[BadW46Writable]))