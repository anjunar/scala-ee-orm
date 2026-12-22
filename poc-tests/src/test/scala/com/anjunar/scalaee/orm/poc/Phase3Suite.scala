package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.schema.{SchemaManager, SchemaMismatch, SchemaMode}
import com.anjunar.scalaee.reflection.Reflection

/** Phase 3 (docs/phase3/report.md): the schema module (9) against PostgreSQL 19's catalogue. */
class Phase3Suite extends LabSuite:

  private def roots = Seq(Reflection.of[Manufacturer], Reflection.of[Product], Reflection.of[Customer], Reflection.of[Order])

  test("the derived schema, created, reads back from the catalogue without a difference"):
    assertEquals(SchemaManager.differences(db, roots*), Vector.empty)
    SchemaManager.validate(db, roots*)
    assertEquals(SchemaManager.run(db, SchemaMode.ApplySafe, roots*), Vector.empty)

  test("constraints: deferrable positions, an enum check, cascading ownership, foreign keys, their names"):
    val o = db.session:
      val s = Session.current
      val o = Order(); val l = OrderLine(); o.lines.add(l); s.save(o); o
    val bad = intercept[Exception](sql(s"update orders set status = 'Lost' where id = '${o.id.get}'"))
    assert(bad.getMessage.contains("orders_status_check"), bad.getMessage)
    val fk = intercept[Exception](sql(s"insert into order_line (id, order_id, position, quantity) values (gen_random_uuid(), gen_random_uuid(), 0, 1)"))
    assert(fk.getMessage.contains("order_line_order_id_fkey"), fk.getMessage)
    // positions swap inside one statement: the unique key is deferrable
    sql(s"insert into order_line (id, order_id, position, quantity) values (gen_random_uuid(), '${o.id.get}', 1, 2)")
    sql(s"update order_line set position = 1 - position where order_id = '${o.id.get}'")
    sql(s"delete from orders where id = '${o.id.get}'")
    assertEquals(sql(s"select count(*)::text from order_line where order_id = '${o.id.get}'").head, "0")

  test("drift: safe changes applied in one transaction, unsafe ones left to plan"):
    sql("drop index order_line_product_id_idx")
    sql("alter table orders drop column note")
    sql("alter table orders add column legacy text")
    sql("alter table customer alter column address_zip set not null")
    val d = SchemaManager.differences(db, roots*)
    assertEquals(d.map(_.kind).toSet, Set("add column", "create index", "drop column", "drop not null"))
    assertEquals(d.filterNot(_.safe).map(_.subject), Vector("orders.legacy"))
    val left = intercept[SchemaMismatch](SchemaManager.applySafe(db, roots*))
    assertEquals(left.changes.map(_.kind), Vector("drop column"))
    assertEquals(SchemaManager.plan(db, roots*), Vector("alter table \"orders\" drop column \"legacy\""))
    intercept[SchemaMismatch](SchemaManager.validate(db, roots*))
    sql("alter table orders drop column legacy")
    SchemaManager.validate(db, roots*)

  test("renames by stable id: a member, then the class's table; the data stays"):
    sql("drop table if exists memo_v3 cascade")
    db.recreateSchema(Reflection.of[MemoV1])
    val id = db.session:
      val m = MemoV1(); m.text.set("kept"); m.stamp.set(7); Session.current.save(m); m.id.get
    val toV2 = SchemaManager.differences(db, Reflection.of[MemoV2])
    assertEquals(toV2.map(_.toString), Vector(
      "safe   rename column memo.text to body", "safe   add column memo.extra", "safe   create index memo.memo_extra_idx"))
    SchemaManager.applySafe(db, Reflection.of[MemoV2])
    assertEquals(db.session(Session.current.get[MemoV2](id).body.get), "kept")
    val toV3 = SchemaManager.differences(db, Reflection.of[MemoV3])
    assertEquals(toV3.map(_.kind), Vector("rename table", "rename constraint", "rename index"))
    SchemaManager.applySafe(db, Reflection.of[MemoV3])
    SchemaManager.validate(db, Reflection.of[MemoV3])
    assertEquals(db.session(Session.current.get[MemoV3](id).stamp.get), 7)
    // the old class no longer fits: its member's id is the column body now, its table memo_v3
    assertEquals(SchemaManager.differences(db, Reflection.of[MemoV1]).map(_.kind).take(2), Vector("rename table", "rename column"))

  test("ormValidate: stable codes for what cannot be mapped; the Order slice passes"):
    import com.anjunar.scalaee.orm.validator.OrmValidator
    assertEquals(OrmValidator.validate(roots), Vector.empty)
    val found = OrmValidator.validate(Seq(Reflection.of[BadBatch], Reflection.of[BadVar], Reflection.of[BadType]))
    assertEquals(found.map(d => d.code -> d.subject).toSet, Set(
      "ORM003" -> "BadBatch.parts", "ORM004" -> "BadVar.name", "ORM001" -> "BadType"), found.mkString("\n"))
    // two versions of one table in one schema
    assertEquals(OrmValidator.validate(Seq(Reflection.of[MemoV1], Reflection.of[MemoV2])).map(_.code), Vector("ORM005"))
    // every root of the registry: the Memo versions share a table, the Bad classes fail; nothing else
    val all = OrmValidator.validate()
    assert(all.forall(d => d.subject.startsWith("Bad") || d.code == "ORM005"), all.mkString("\n"))

  test("WP4: ormValidate names the source position of what a finding names"):
    import com.anjunar.scalaee.orm.validator.{OrmValidator, Positions}
    val positions = Positions.load(getClass.getClassLoader)
    val found = OrmValidator.validate(Seq(Reflection.of[BadBatch], Reflection.of[BadVar], Reflection.of[BadType]))
    val at = found.map(d => d.code -> Positions.of(d, positions).map(p => (p.file.split('/').last, p.line))).toMap
    // the member where the finding names one (BadModel.scala: `val parts` on line 11, `var name` on line 18), else the class
    assertEquals(at("ORM003"), Some(("BadModel.scala", 11)), found.mkString("\n"))
    assertEquals(at("ORM004"), Some(("BadModel.scala", 18)))
    assertEquals(at("ORM001").map(_._1), Some("BadModel.scala"))
    assert(found.map(Positions.render(_, positions)).forall(_.matches("""\[ORM\d+\] .* \(.*BadModel\.scala:\d+:\d+\)""")),
      found.map(Positions.render(_, positions)).mkString("\n"))

  test("1.2: a finding of the schema names the class of the key, not every root, and its position; a mapping error its member"):
    import com.anjunar.scalaee.orm.validator.{OrmValidator, Positions}
    val positions = Positions.load(getClass.getClassLoader)
    def lines(found: Vector[com.anjunar.scalaee.orm.validator.Diagnostic]) =
      found.map(d => (d.code, d.subject, Positions.of(d, positions).map(p => p.file.split('/').last -> p.line)))
    // `final class BadW13Member` is on line 36 of Wp13Model.scala, `val when` of BadType on line 22 of BadModel.scala
    assertEquals(lines(OrmValidator.validate(Reflection.of[BadW13Member] +: roots)),
      Vector(("ORM005", "BadW13Member", Some("Wp13Model.scala" -> 36))))
    assertEquals(lines(OrmValidator.validate(Seq(Reflection.of[BadType]))), Vector(("ORM001", "BadType", Some("BadModel.scala" -> 22))))

  test("WP4: ormMigrationPreview with the application's MigrationSettings"):
    import com.anjunar.scalaee.orm.validator.MigrationPreview
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp4_preview.db")
    java.nio.file.Files.createDirectories(file.getParent)
    java.nio.file.Files.deleteIfExists(file)
    val url = "jdbc:sqlite:" + file.toString.replace('\\', '/')
    val plain = MigrationPreview(url, roots)
    assert(plain.head.contains("migration preview"), plain.mkString("\n"))
    val withSettings = MigrationPreview(url, roots, Some("com.anjunar.scalaee.orm.poc.Wp4Settings"))
    assertEquals(withSettings.head, plain.head)
    val wrong = intercept[IllegalArgumentException](MigrationPreview(url, roots, Some("no.Such")))
    assert(wrong.getMessage.contains("no object of that name"), wrong.getMessage)

  test("ormVerify: every statement of every root prepared against the database; the schema compared"):
    import com.anjunar.scalaee.orm.validator.OrmValidator
    assertEquals(OrmValidator.verify(url, roots), Vector.empty)
    sql("alter table order_line rename column quantity to qty")
    try
      val found = OrmValidator.verify(url, roots)
      assert(found.nonEmpty && found.forall(_.code == "ORM101"), found.mkString("\n"))
      assert(found.exists(_.subject == "Order load step Order.lines"), found.mkString("\n"))
    finally sql("alter table order_line rename column qty to quantity")
