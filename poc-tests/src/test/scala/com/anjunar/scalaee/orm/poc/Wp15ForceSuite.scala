package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP15's last lock modes (D-S5): `forceIncrement` (JPA's `*_FORCE_INCREMENT`) and `forShare` (`PESSIMISTIC_READ`). */
class Wp15ForceSuite extends LabSuite:

  private def forced(d: Database, raw: String => Long): Unit =
    d.recreateSchema(Reflection.of[Manufacturer], Reflection.of[Product], Reflection.of[Customer], Reflection.of[Order])
    val id = d.session:
      val o = Order(); o.note.set(Some("a")); Session.current.save(o); o.id.get
    // a bump without a change: the version rises; a copy read before is stale
    val stale = d.session(Session.current.get[Order](id))
    d.session:
      val o = Session.current.get[Order](id)
      Session.current.forceIncrement(o)
      assertEquals(o.version.get, 1L)
      assertEquals(raw(id.toString), 1L)
      o.note.set(Some("b")) // a local edit stays pending and saves at the raised version
      assert(Session.current.save(o))
      assertEquals(o.version.get, 2L)
    d.session:
      stale.note.set(Some("old"))
      intercept[StaleAggregate](Session.current.saveAll(Seq(stale)))
    // stale itself, and rolled back with its transaction
    d.session:
      val o = Session.current.get[Order](id)
      Session.current.transaction(Session.current.forceIncrement(o))
      assertEquals(raw(id.toString), 3L)
      intercept[RuntimeException](Session.current.transaction {
        Session.current.forceIncrement(o)
        assertEquals(o.version.get, 4L)
        throw new RuntimeException("rollback")
      })
      assertEquals((o.version.get, raw(id.toString)), (3L, 3L), "rolled back")
    d.session:
      intercept[StaleAggregate](Session.current.forceIncrementAll(Seq(stale)))
      intercept[IllegalArgumentException](Session.current.forceIncrement(Order()))

  test("forceIncrement on PostgreSQL: the version rises, an older copy is stale, a rollback puts it back"):
    forced(db, id => sql("select version::text from orders where id = $1::uuid", id).head.nn.toLong)

  test("forceIncrement on SQLite"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp15f.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try
      val d = new Database(lite, dialect = Sqlite.dialect)
      forced(d, id => { val c = lite.lease(); try c.query("select cast(version as text) from orders where id = ?1", Seq(id)).head.nn.toLong finally c.release(false) })
    finally lite.close()

  test("forShare: for share of the root rows; a second sharer is no conflict, a writer waits"):
    val (ids, _) = fixture(1, 1)
    val id = ids.head
    assert(db.session(Session.current.query[Order].where(_.id === id).forShare.compiled.sql.contains(" for share of r")))
    assert(db.session(Session.current.query[Order].where(_.id === id).forShare.noWait.compiled.sql.contains(" for share of r nowait")))
    db.session:
      Session.current.transaction:
        assertEquals(Session.current.query[Order].where(_.id === id).forShare.list.map(_.id.get), Vector(id))
        // another transaction may share the lock, but not take the row for an update
        db.session:
          Session.current.transaction:
            assertEquals(Session.current.query[Order].where(_.id === id).forShare.noWait.list.size, 1)
        intercept[LockNotAvailable](db.session(Session.current.transaction(
          Session.current.query[Order].where(_.id === id).noWait.forUpdate.list)))