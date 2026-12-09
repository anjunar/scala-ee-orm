package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP15 step 4 (D-S5, F-UP12): the elements of a root's owned collection: listed with their roots, updated and deleted
  * in bulk with the roots' versions raised. On PostgreSQL and SQLite.
  */
class Wp15ElementSuite extends LabSuite:

  private def account(name: String, mails: (String, Boolean)*): W15EAccount =
    val a = new W15EAccount
    a.name.set(name)
    for (v, ok) <- mails do
      val m = new W15EMail
      m.value.set(v); m.verified.set(ok)
      a.emails.add(m)
    for (l, q) <- Seq("x" -> 1, "y" -> 2) do
      val e = new W15EEntry
      e.label.set(l); e.qty.set(q)
      a.entries.add(e)
    a

  private def check(db: Database): Unit =
    db.recreateSchema(Reflection.of[W15EAccount])
    val (anna, bob) = db.session:
      val s = Session.current
      val a = account("anna", "Anna@Example.org" -> true, "anna@old.org" -> false)
      val b = account("bob", "bob@example.org" -> false)
      s.saveAll(Seq(a, b))
      (a.id.get, b.id.get)
    // F-UP12: an element found by its own columns, answered with its root
    db.session:
      val s = Session.current
      val found = s.elements[W15EAccount, W15EMail](_.emails).where((_, m) => lower(m.value.col) === "anna@example.org").list
      assertEquals(found.map((a, m) => (a.name.get, m.value.get)), Vector(("anna", "Anna@Example.org")))
      val (a, m) = found.head
      assert(a.emails.snapshot.exists(_ eq m), "the element is the instance in its root's set")
      assert(s.get[W15EAccount](anna) eq a, "the root is the session's instance")
      val all = s.elements[W15EAccount, W15EMail](_.emails).where((a, _) => a.name =!= "nobody").orderBy((_, m) => m.value.asc).list
      assertEquals(all.map(_._2.value.get), Vector("Anna@Example.org", "anna@old.org", "bob@example.org"))
      assertEquals(s.elements[W15EAccount, W15EMail](_.emails).where((_, m) => m.verified === false).limit(1).list.size, 1)
      assertEquals(s.elements[W15EAccount, W15EEntry](_.entries).where((_, e) => e.qty > 1).list.map(_._1.name.get).sorted, Vector("anna", "bob"))
    // bulk update of elements, by an expression and a value; the roots' versions rise
    db.session:
      val s = Session.current
      val stale = s.get[W15EAccount](bob)
      val v0    = stale.version.get
      assertEquals(s.elements[W15EAccount, W15EMail](_.emails).set((_, m) => m.hits := m.hits.col + 5)
        .set((_, m) => m.verified := true).where((a, _) => a.name === "bob").execute(), 1)
      assertEquals(s.query[W15EAccount].where(_.name === "bob").select(_.version.col).list, Vector(v0 + 1))
      assertEquals(s.query[W15EAccount].where(_.name === "anna").select(_.version.col).list, Vector(v0))
      stale.name.set("bobby")
      intercept[StaleAggregate](s.save(stale))
    db.session:
      val b = Session.current.get[W15EAccount](bob)
      assertEquals(b.emails.snapshot.map(m => (m.hits.get, m.verified.get)), Vector((5, true)))
      assertEquals(b.version.get, 1L, "saved at 0, raised once")
    // bulk delete of set elements
    db.session:
      val s = Session.current
      assertEquals(s.elements[W15EAccount, W15EMail](_.emails).where((_, m) => m.verified === false).delete(), 1)
      assertEquals(s.get[W15EAccount](anna).emails.snapshot.map(_.value.get), Vector("Anna@Example.org"))
      assertEquals(s.get[W15EAccount](anna).version.get, 1L, "saved at 0, raised by the delete")
      // refusals: a list's elements, a path through the root in a set, a root's column
      intercept[MappingException](s.elements[W15EAccount, W15EEntry](_.entries).delete())
      intercept[MappingException](s.elements[W15EAccount, W15EEntry](_.entries).set((a, e) => e.qty := length(a.name.col)).execute())
      intercept[MappingException](s.elements[W15EAccount, W15EEntry](_.entries).set((a, _) => a.name := "z").execute())
      intercept[MappingException](s.elements[W15EAccount, W15EMail](_.name))
    // an element update with a list: values only change, positions stay
    db.session:
      val s = Session.current
      assertEquals(s.elements[W15EAccount, W15EEntry](_.entries).set((_, e) => e.qty := e.qty.col * 10).execute(), 4)
    db.session:
      assertEquals(Session.current.get[W15EAccount](anna).entries.snapshot.map(e => s"${e.label.get}${e.qty.get}"), Vector("x10", "y20"))
    db.readOnlySession:
      intercept[IllegalStateException](Session.current.elements[W15EAccount, W15EMail](_.emails).delete())

  test("elements of an owned collection on PostgreSQL"):
    check(db)

  test("elements of an owned collection on SQLite"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp15e.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try check(new Database(lite, dialect = Sqlite.dialect))
    finally lite.close()