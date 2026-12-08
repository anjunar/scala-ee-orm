package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.validation.{OrmValidation, UniqueKeys}
import com.anjunar.scalaee.property.path.PropertyPath
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.validation.{ConstraintViolationException, Path, Violations}

/** WP8 (Validation's Q-V21, A-V4): a violation's canonical path, from Validation before a save and from the database's
  * unique key after it, compared as `PropertyPath` values.
  */
class Wp8Suite extends LabSuite:

  private def vdb = new Database(source, validator = OrmValidation.validator(OrmValidation.factory().validator))

  private val name  = PropertyPath[VTeam](_.name)
  private val nicks = PropertyPath[VTeam](_.members.each.nick)
  private val keys  = UniqueKeys("v_team_name_key" -> name)

  override def beforeAll(): Unit =
    super.beforeAll()
    db.recreateSchema(Reflection.of[Manufacturer], Reflection.of[VTeam])
    sql("alter table v_team add constraint v_team_name_key unique (name)")

  private def team(n: String, members: String*): VTeam =
    val t = VTeam()
    t.name.set(n)
    members.foreach { nick => val m = VMember(); m.nick.set(nick); t.members.add(m) }
    t

  test("Validation's violations before a save carry the canonical path, with each for an element; Violations.at finds them"):
    vdb.session:
      val s = Session.current
      val e = intercept[ConstraintViolationException](s.save(team("", "ada", "")))
      val v = e.violations
      assertEquals(v.at(name).map(_.path), Vector(Path.of("name")))
      assertEquals(v.at(nicks).map(_.path.render), Vector("members[1].nick"))
      assertEquals(v.all.flatMap(_.propertyPath).toSet, Set[PropertyPath[?, ?]](name, nicks))

  test("a unique key the database refuses is a violation whose path equals Validation's for the same member"):
    val taken = s"Reds-${java.util.UUID.randomUUID().toString.take(8)}"
    vdb.session(Session.current.save(team(taken)))
    val fromDb = vdb.session:
      val s = Session.current
      val t = team(taken)
      intercept[ConstraintViolationException](keys.saving(t)(s.save(t))).violations
    val fromValidation = vdb.session:
      intercept[ConstraintViolationException](Session.current.save(team(""))).violations
    val db1 = fromDb.all.head
    val v1  = fromValidation.at(name).head
    assertEquals(db1.propertyPath, v1.propertyPath, "one canonical path from both sources")
    assertEquals(db1.path, v1.path)
    assertEquals((db1.constraint.name, db1.invalidValue, db1.message), ("UniqueKey", taken, "is taken already"))
    assertEquals(db1.rootClass, v1.rootClass)
    val both = Violations(fromDb.all ++ fromValidation.all, Vector.empty, Vector.empty)
    assertEquals(both.at(name).size, 2, "Violations.at finds the database's and Validation's")

  test("a unique key of another root, or one not named, stays a UniqueViolation; a path through a collection is refused"):
    val taken = s"Blues-${java.util.UUID.randomUUID().toString.take(8)}"
    vdb.session(Session.current.save(team(taken)))
    vdb.session:
      val s = Session.current
      val t = team(taken)
      intercept[UniqueViolation](UniqueKeys("another_key" -> name).saving(t)(s.save(t)))
    vdb.session:
      val s = Session.current
      val t = team(taken)
      intercept[UniqueViolation](UniqueKeys("v_team_name_key" -> PropertyPath[Customer](_.name)).saving(t)(s.save(t)))
    intercept[IllegalArgumentException](UniqueKeys("v_member_nick_key" -> nicks))

  test("the ORM's queries name members by the same paths: a query on the path Validation reported finds the row"):
    val taken = s"Greens-${java.util.UUID.randomUUID().toString.take(8)}"
    vdb.session(Session.current.save(team(taken, "zed")))
    db.session:
      val s     = Session.current
      val found = s.query[VTeam].where(t => t.name === taken).list
      assertEquals(found.map(_.name.get), Vector(taken))
      assertEquals(PropertyPath[VTeam](_.name), name, "the path a query's selector captures is the violation's")
