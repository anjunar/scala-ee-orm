package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.property.Property
import com.anjunar.scalaee.reflection.Reflection

/** WP6 of 1.1 (14.3, Q-O15): the owner pointer `@Owner` on PostgreSQL and SQLite. */
abstract class Wp6Suite extends munit.FunSuite:
  protected def open(): (ConnectionSource, Database)
  private var source: ConnectionSource = null
  protected var db: Database           = null

  override def beforeAll(): Unit =
    val (s, d) = open()
    source = s; db = d
    db.recreateSchema(Reflection.of[Album])

  override def afterAll(): Unit = source.close()

  private def track(n: String) = { val t = Track(); t.name.set(n); t }
  private def credit(n: String) = { val c = Credit(); c.who.set(n); c }
  private def same(a: Option[Any], b: AnyRef): Boolean = a.exists(_.asInstanceOf[AnyRef] eq b)

  test("mapping: no column for the pointer; on a root, at the wrong class or as a Ref it is refused (ORM007)"):
    val track = db.schema(Reflection.of[Album]).table("track").get
    assert(!track.columns.exists(_.name == "album"), track.columns.map(_.name).mkString(", "))
    assert(track.columns.exists(_.name == "album_id"))
    import com.anjunar.scalaee.orm.validator.OrmValidator
    assertEquals(OrmValidator.validate(Seq(Reflection.of[Album])), Vector.empty)
    val found = OrmValidator.validate(Seq(Reflection.of[BadOwnerRoot], Reflection.of[BadOwnerHolder], Reflection.of[BadOwnerRefHolder]))
    assertEquals(found.map(d => d.code -> d.subject).toSet,
      Set("ORM007" -> "BadOwnerRoot", "ORM007" -> "BadOwnerHolder", "ORM007" -> "BadOwnerRefHolder"), found.mkString("\n"))
    assert(found.exists(_.message.contains("never a Ref")), found.mkString("\n"))

  test("a new aggregate gets its pointers at its first save; from then on at once, also inside a batch"):
    db.session:
      val s = Session.current
      val a = Album(); a.title.set("first")
      val t1 = track("one")
      t1.credits.add(credit("c1"))
      a.tracks.add(t1)
      assertEquals(t1.album.get, None, "a new aggregate the ORM has not met")
      val early = Album(); val e1 = track("early"); early.tracks.add(e1)
      s.track(early)
      assert(same(e1.album.get, early), "track sets them before the first save")
      val e2 = track("later"); early.tracks.add(e2)
      assert(same(e2.album.get, early), "and keeps them")
      val changes = s.saveChanges(a)
      assert(!changes.exists(_.properties.exists(p => p.property == "album" || p.property == "track")), changes.mkString("\n"))
      assert(same(t1.album.get, a) && same(t1.credits.snapshot.head.track.get, t1), "set at the save")
      val t2 = track("two")
      val c2 = credit("c2")
      t2.credits.add(c2)
      var inside = (false, false)
      Property.batch {
        a.tracks.add(t2)
        inside = (same(t2.album.get, a), same(c2.track.get, t2))
      }
      assertEquals(inside, (true, true), "at the add, inside the batch, the new track's credits too")
      val c3 = credit("c3")
      t2.credits.add(c3)
      assert(same(c3.track.get, t2), "below an adopted track")
      a.tracks.remove(t1)
      assertEquals(t1.album.get, None, "unset on remove")
      val tag = AlbumTag(); tag.label.set("x")
      a.tags.add(tag)
      assert(same(tag.album.get, a))
      val cv1 = Cover(); cv1.url.set("u1")
      a.cover.set(Some(cv1))
      assert(same(cv1.album.get, a))
      val cv2 = Cover(); cv2.url.set("u2")
      a.cover.set(Some(cv2))
      assert(cv1.album.get.isEmpty && same(cv2.album.get, a), "the replaced one is unset")
      s.save(a)

  test("F-C4-13: the pointer right after add and remove, case by case, before any save"):
    val id = db.session:
      val a = Album(); a.title.set("cases")
      val t = track("loaded"); t.credits.add(credit("old")); a.tracks.add(t)
      Session.current.save(a); a.id.get
    // a new root no session has met: no hook yet (Property has no holder hook at construction); track or save sets it
    val fresh = Album(); val ft = track("f"); fresh.tracks.add(ft)
    assertEquals(ft.album.get, None, "a new root no session met")
    db.session:
      Session.current.track(fresh)
      assert(same(ft.album.get, fresh), "track sets it")
      val ft2 = track("f2"); fresh.tracks.add(ft2)
      assert(same(ft2.album.get, fresh), "and keeps it from then on")
      fresh.tracks.remove(ft2)
      assertEquals(ft2.album.get, None)
    def cases(load: Session => Album)(using Session): Unit =
      val s = Session.current
      val a = load(s)
      // a new child added to a loaded root
      val t = track("new"); a.tracks.add(t)
      assert(same(t.album.get, a), "a new child of a loaded root")
      // its own new child, added before and after it entered
      val before = credit("before"); val t2 = track("new2"); t2.credits.add(before); a.tracks.add(t2)
      assert(same(before.track.get, t2), "a grandchild added before its parent entered")
      val after = credit("after"); t.credits.add(after)
      assert(same(after.track.get, t), "a grandchild added after")
      // a new child of a loaded owned element (element inside element)
      val loaded = a.tracks.snapshot.find(_.name.get == "loaded").get
      val c = credit("nested"); loaded.credits.add(c)
      assert(same(c.track.get, loaded), "a new child of a loaded element")
      loaded.credits.remove(c)
      assertEquals(c.track.get, None, "unset on remove from a loaded element")
      a.tracks.remove(t)
      assertEquals(t.album.get, None, "unset on remove from a loaded root")
      // the owned to-one and a set
      val cv = Cover(); a.cover.set(Some(cv))
      assert(same(cv.album.get, a))
      a.cover.set(None)
      assertEquals(cv.album.get, None)
      val tag = AlbumTag(); a.tags.add(tag)
      assert(same(tag.album.get, a))
      a.tags.remove(tag)
      assertEquals(tag.album.get, None)
    db.session(cases(_.get[Album](id)))
    db.session(cases(_.query[Album].where(_.title === "cases").list.head))
    db.readOnlySession(cases(_.get[Album](id)))

  test("loading sets the pointers: the owned to-one with its owner, a collection when it loads"):
    val id = db.session:
      val a = Album(); a.title.set("loaded")
      val t = track("t"); t.credits.add(credit("c"))
      a.tracks.add(t)
      val cv = Cover(); a.cover.set(Some(cv))
      Session.current.save(a)
      a.id.get
    db.session:
      val a = Session.current.get[Album](id)
      assert(same(a.cover.get.get.album.get, a), "the owned to-one, read with its owner")
      val t = a.tracks.snapshot.head
      assert(same(t.album.get, a), "set when the list loaded")
      assert(same(t.credits.snapshot.head.track.get, t), "and one level down")
      val t2 = track("t2")
      a.tracks.add(t2)
      assert(same(t2.album.get, a), "a loaded holder is hooked")
      Session.current.save(a)
    db.session:
      val a = Session.current.get[Album](id)
      assertEquals(a.tracks.snapshot.map(_.name.get).toList, List("t", "t2"))

  test("a move within the aggregate keeps the id and writes the parent column; to another aggregate it is refused"):
    val id = db.session:
      val a = Album()
      val (t1, t2) = (track("t1"), track("t2"))
      t1.credits.add(credit("moving")); t1.credits.add(credit("staying"))
      a.tracks.add(t1); a.tracks.add(t2)
      Session.current.save(a)
      a.id.get
    val moved = db.session:
      val s  = Session.current
      val a  = s.get[Album](id)
      val Seq(t1, t2) = a.tracks.snapshot
      val c  = t1.credits.snapshot.head
      t2.credits.add(c)
      assert(same(c.track.get, t2), "the add sets it")
      t1.credits.remove(c)
      assert(same(c.track.get, t2), "the remove from the old owner leaves it")
      val changes = s.saveChanges(a)
      assert(changes.forall(ch => ch.kind == ChangeKind.Updated && ch.path == "Track.credits"), changes.mkString("\n"))
      assertEquals(changes.filter(_.properties.exists(_.property == "track_id")).map(_.id), Vector(c.id.get),
        "an update of the parent column; the staying one moved up")
      // and into a track this save inserts
      val t3 = track("t3")
      a.tracks.add(t3)
      t3.credits.add(c); t2.credits.remove(c)
      s.save(a)
      c.id.get
    db.session:
      val s = Session.current
      val a = s.get[Album](id)
      val names = a.tracks.snapshot.map(t => t.name.get -> t.credits.snapshot.map(_.id.get)).toMap
      assertEquals(names, Map("t1" -> names("t1"), "t2" -> Vector.empty, "t3" -> Vector(moved)))
      assertEquals(names("t1").size, 1)
      val other = Album(); other.tracks.add(track("o")); s.save(other)
      val c = a.tracks.snapshot.find(_.name.get == "t3").get.credits.snapshot.head
      a.tracks.snapshot.find(_.name.get == "t3").get.credits.remove(c)
      other.tracks.snapshot.head.credits.add(c)
      intercept[IllegalArgumentException](s.saveAll(Seq(a, other)))

  test("a save refuses a pointer that contradicts containment, before any SQL"):
    db.session:
      val s     = Session.current
      val a     = Album(); a.tracks.add(track("x"))
      val other = Album()
      s.save(a)
      a.tracks.snapshot.head.album.set(Some(other))
      val before = s.statementCount
      intercept[IllegalStateException](s.save(a))
      assertEquals(s.statementCount, before)

class Wp6PostgresSuite extends Wp6Suite:
  protected def open() =
    val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
    val admin  = new JdbcSource(server + "postgres?user=postgres")
    val c      = admin.lease()
    if c.query("select datname from pg_database where datname = 'orm_wp6'", Nil).isEmpty then c.query("create database orm_wp6", Nil)
    c.release(false)
    admin.close()
    val s = new JdbcSource(server + "orm_wp6?user=postgres")
    (s, new Database(s))

class Wp6SqliteSuite extends Wp6Suite:
  protected def open() =
    val dir = java.nio.file.Paths.get("target", "sqlite")
    java.nio.file.Files.createDirectories(dir)
    val file = dir.resolve("orm_wp6.db")
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val s = SqliteJdbcSource.file(file)
    (s, new Database(s, dialect = Sqlite.dialect))
