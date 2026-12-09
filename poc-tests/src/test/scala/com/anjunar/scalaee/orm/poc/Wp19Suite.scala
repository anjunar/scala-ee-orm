package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.ConstraintKind
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP19 (A-O11, F-UP8, D-S1): `@Required` and `ValidationFailed`, `@OrderBy`, the owner key's name, `@References`, the
  * development mode's report. On PostgreSQL and SQLite.
  */
class Wp19Suite extends LabSuite:

  private def slot(label: String, rank: Int, tag: Option[String] = Some("t")): W19Slot =
    val s = new W19Slot
    s.label.set(label); s.rank.set(rank); s.tag.set(tag)
    s

  private def check(db: Database): Unit =
    db.recreateSchema(Reflection.of[W19Token], Reflection.of[W19Account], Reflection.of[W19Owner])
    val (accountId, slotIds, itemId) = db.session:
      val s = Session.current
      val ann = new W19Owner; ann.name.set("ann")
      val bob = new W19Owner; bob.name.set("bob")
      val cid = new W19Owner; cid.name.set("cid")
      s.saveAll(Seq(ann, bob, cid))
      val a = new W19Account
      // @Required: an empty reference and None, and below, an owned slot's None, all at once, before any SQL
      a.slots.add(slot("x", 1, None))
      val before = s.statementCount
      val e = intercept[ValidationFailed](s.save(a))
      assertEquals(e.violations.map(_.path).sorted, Vector("note", "owner", "slots[0].tag"))
      assertEquals(s.statementCount, before)
      a.owner.set(Ref.of(ann)); a.note.set(Some("n"))
      a.slots.clear()
      for (l, r) <- Seq("b" -> 1, "a" -> 1, "c" -> 5, "d" -> 0) do a.slots.add(slot(l, r))
      val i = new W19Item; i.label.set("i1")
      a.items.add(i)
      a.watchers.add(Ref.of(bob)); a.watchers.add(Ref.of(cid)); a.watchers.add(Ref.of(ann))
      s.save(a)
      (a.id.get, a.slots.snapshot.map(x => x.label.get -> x.id.get).toMap, i.id.get)
    // @OrderBy on load: rank desc, then label; the references by the target's name, descending
    db.session:
      val a = Session.current.get[W19Account](accountId)
      assertEquals(a.slots.snapshot.map(_.label.get).toVector, Vector("c", "a", "b", "d"))
      assertEquals(a.watchers.snapshot.toVector.map(_.get.name.get), Vector("cid", "bob", "ann"))
      assertEquals(a.items.snapshot.map(_.label.get), Vector("i1"))
    // F-UP8: the owner key is the one @Column names
    val sch = db.schema(Reflection.of[W19Token], Reflection.of[W19Account], Reflection.of[W19Owner])
    val item = sch.table("w19_item").get
    assert(item.columns.exists(_.name == "account_key"), item.columns.map(_.name).toString)
    assert(!item.columns.exists(_.name == "w19_account_id"))
    // @Required in the schema: NOT NULL
    val acc = sch.table("w19_account").get
    assertEquals(acc.columns.filter(c => Set("owner_id", "note")(c.name)).map(_.nullable), Vector(false, false))
    // D-S1: @References keys
    val tok = sch.table("w19_token").get
    val fks = tok.constraints.filter(_.kind == ConstraintKind.ForeignKey).map(k => (k.columns.last, k.references.get, k.cascade)).sortBy(_._1)
    assertEquals(fks, Vector(("account_id", "w19_account", false), ("item", "w19_item", false), ("slot", "w19_slot", true)))
    db.session:
      val s = Session.current
      val t = new W19Token
      t.account.set(Ref(accountId)); t.slot.set(slotIds("c")); t.item.set(Some(itemId))
      s.save(t)
      val bad = new W19Token
      bad.account.set(Ref(accountId)); bad.slot.set(UUID.randomUUID())
      intercept[OrmException](s.save(bad)) // the key refuses an id no slot has
    // Restrict: the item cannot go while a token names it; Cascade: removing the slot removes the token
    db.session:
      val s = Session.current
      val a = s.get[W19Account](accountId)
      a.items.clear()
      // a save maps a violated key as a database error: its code does not say whether the save removed a named row or named a missing one
      intercept[DatabaseError](s.save(a))
    db.session:
      val s = Session.current
      val a = s.get[W19Account](accountId)
      a.slots.snapshot.find(_.label.get == "c").foreach(a.slots.remove)
      s.save(a)
      assertEquals(s.query[W19Token].count, 0L)
    // the development mode: an unsaved change is reported when the session closes; a saved one is not
    val reports = scala.collection.mutable.ArrayBuffer.empty[String]
    db.developmentMode(reports += _)
    try
      db.session:
        Session.current.get[W19Account](accountId).note.set(Some("changed"))
      assertEquals(reports.size, 1)
      assert(reports.head.contains(s"W19Account $accountId"), reports.head)
      assert(reports.head.contains("note"), reports.head)
      db.session:
        val s = Session.current
        val a = s.get[W19Account](accountId)
        a.note.set(Some("saved"))
        s.save(a)
      db.readOnlySession(Session.current.get[W19Account](accountId))
      assertEquals(reports.size, 1)
    finally db.developmentMode(null)

  test("@Required, @OrderBy, the owner key's name, @References, the development mode on PostgreSQL"):
    check(db)

  test("the same on SQLite"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp19.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try check(new Database(lite, dialect = Sqlite.dialect))
    finally lite.close()

  test("refusals"):
    def refused(d: com.anjunar.scalaee.reflection.ClassDescriptor[?]): String = intercept[MappingException](db.schema(d)).getMessage
    assert(refused(Reflection.of[BadW19Required]).contains("@Required is for a Ref or an Option"))
    assert(refused(Reflection.of[BadW19ListOrder]).contains("a list keeps its order"))
    assert(refused(Reflection.of[BadW19Unknown]).contains("has no column member nope"))
    assert(refused(Reflection.of[BadW19References]).contains("@References is on a UUID"))