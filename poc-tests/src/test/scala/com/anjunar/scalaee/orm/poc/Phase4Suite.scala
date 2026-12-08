package com.anjunar.scalaee.orm.poc

import scala.collection.mutable

import com.anjunar.scalaee.orm.*

/** Phase 4 (docs/phase4/report.md): what `save` answers (4.3, P1-F6) and when observers hear of it (8.4). */
class Phase4Suite extends LabSuite:

  private def saved(): java.util.UUID =
    val (ids, _) = fixture(1, 3)
    ids.head

  test("saveChanges: the root and its elements, inserted, changed, moved and deleted, with old and new values"):
    val id = saved()
    db.session:
      val s = Session.current
      val o = s.get[Order](id)
      assertEquals(s.saveChanges(o), Vector.empty, "nothing changed")
      o.note.set(Some("changed"))
      o.lines(0).quantity.set(10)
      val gone = o.lines.removeAt(2)
      val l = OrderLine(); l.quantity.set(7); l.product.set(o.lines(0).product.get)
      o.lines.insert(0, l)
      val changes = s.saveChanges(o)
      val lines   = changes.map(c => (c.kind, c.path, c.properties.map(p => s"${p.property}:${p.before.render}>${p.after.render}").mkString(",")))
      assertEquals(lines.head, (ChangeKind.Updated, "Order", "note:null>\"changed\""))
      assert(lines.contains((ChangeKind.Deleted, "Order.lines", s"product:${gone.product.get.id.map(i => "\"" + i + "\"").getOrElse("null")}>null,quantity:3>null")), lines.mkString("\n"))
      assert(changes.exists(c => c.kind == ChangeKind.Inserted && c.entity.contains(l)), lines.mkString("\n"))
      assert(lines.contains((ChangeKind.Updated, "Order.lines", "quantity:1>10,position:0>1")), lines.mkString("\n"))
      assert(lines.contains((ChangeKind.Updated, "Order.lines", "position:1>2")), lines.mkString("\n"))
      assertEquals(changes.size, 5)
      assert(changes.forall(_.root eq o))

  test("observers: after the statement, after the commit, never after a rollback; a delete too"):
    val id    = saved()
    val heard = mutable.ArrayBuffer.empty[String]
    val obs   = new SaveObserver:
      def saved(session: Session, changes: Vector[EntityChange]): Unit =
        heard += changes.map(c => s"${c.kind} ${c.path}").mkString(", ")
    val odb = new Database(source, observers = Seq(obs))
    odb.session:
      val s = Session.current
      val o = s.get[Order](id)
      o.note.set(Some("one"))
      s.save(o)
      assertEquals(heard.toList, List("Updated Order"))
      s.transaction:
        o.note.set(Some("two")); s.save(o)
        assertEquals(heard.size, 1, "not before the commit")
      assertEquals(heard.toList, List("Updated Order", "Updated Order"))
      intercept[IllegalStateException]:
        s.transaction:
          o.note.set(Some("three")); s.save(o)
          throw new IllegalStateException("abort")
      assertEquals(heard.size, 2, "nothing after a rollback")
      s.delete(o)
      assertEquals(heard.last, "Deleted Order")
