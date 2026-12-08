package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.validation.OrmValidation
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.validation.ConstraintViolationException

/** Phase 4 (docs/phase4/report.md): Scala EE Validation before every save (8.3, XR-V4). */
class ValidationSuite extends LabSuite:

  private def vdb = new Database(source, validator = OrmValidation.validator(OrmValidation.factory().validator))

  override def beforeAll(): Unit =
    super.beforeAll()
    db.recreateSchema(Reflection.of[Manufacturer], Reflection.of[VTeam])

  test("a violation in the root or in an owned element is thrown before any SQL; a valid aggregate is saved"):
    val v = vdb
    v.session:
      val s = Session.current
      val t = VTeam(); t.name.set("")
      val m = VMember(); m.nick.set("ada"); m.score.set(-1); t.members.add(m)
      val e = intercept[ConstraintViolationException](s.save(t))
      assertEquals(e.violations.lines.toSet, Set("name: must not be blank", "members[0].score: must be greater than or equal to 0"), e.violations.lines.mkString("\n"))
      assertEquals(s.statementCount, 0, "nothing sent")
      t.name.set("Reds"); m.score.set(3)
      assert(s.save(t))

  test("validating loads nothing: a collection that is not loaded is skipped, a Ref is not followed"):
    val v = vdb
    val (id, maker) = v.session:
      val s = Session.current
      val mk = Manufacturer(); mk.name.set("Acme"); s.save(mk)
      val t = VTeam(); t.name.set("Blues"); t.sponsor.set(Ref.of(mk))
      val m = VMember(); m.nick.set("bob"); t.members.add(m)
      s.save(t)
      (t.id.get, mk.id.get)
    sql("update v_member set nick = '' where v_team_id = $1::uuid", id.toString) // invalid in the database
    sql("update manufacturer set name = '' where id = $1::uuid", maker.toString)
    v.session:
      val s = Session.current
      val t = s.get[VTeam](id)
      t.name.set("Greens")
      val before = s.statementCount
      assert(s.save(t), "the unloaded members are not validated, so their blank nick goes unseen")
      assertEquals(s.statementCount, before + 1, "one statement: the save; no load for validation")
      assert(!t.members.isLoaded)
      t.members.size                                    // loaded now: validated with the next save
      t.name.set("Golds")
      val e = intercept[ConstraintViolationException](s.save(t))
      assertEquals(e.violations.lines, Vector("members[0].nick: must not be blank"))
