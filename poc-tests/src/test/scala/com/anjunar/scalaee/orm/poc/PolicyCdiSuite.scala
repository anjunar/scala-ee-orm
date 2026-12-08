package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.policy.{PolicyConditions, SharingRow}
import com.anjunar.scalaee.property.path.PropertyPath
import com.anjunar.scalaee.property.policy.{Mode, PolicySession, State}
import com.anjunar.scalaee.reflection.Reflection

/** Property Policy's A-PP3 (policy 11.4; docs/pp4/report.md): `PolicySession` and `ObjectDecisions`, traits with generic
  * methods and default arguments, behind CDI's client proxy of a request-scoped producer, on the JVM.
  */
class PolicyCdiSuite extends LabSuite:

  override def beforeAll(): Unit =
    super.beforeAll()
    db.recreateSchema(Reflection.of[KitMemberRow], Reflection.of[KitGroupRow], Reflection.of[SharingRow])

  private def described(name: String) =
    Reflection.registry.find("com.anjunar.scalaee.orm.poc." + name).getOrElse(throw new IllegalStateException("not described: " + name))

  test("A-PP3: a request-scoped PolicySession through its client proxy, generic methods and default arguments included"):
    val ann = UUID.randomUUID()
    val member = db.session:
      val m = KitMemberRow(); m.id.set(ann); m.nickName.set("ann-cdi"); m.email.set("ann@example.org")
      Session.current.save(m)
      m
    CdiTestKit.of(Seq("PolicyCaller", "PolicySessions").map(described)*).run { c =>
      c.inRequest:
        c.select[PolicyCaller].get.signIn(ann)
        val s = c.select[PolicySession].get
        assert(!s.getClass.getName.contains("SessionImpl"), s"a client proxy, not the session itself: ${s.getClass.getName}")
        val email = PropertyPath[KitMemberRow](_.email)
        // defaults (state, owner) and a generic method through the proxy
        assert(s.on(member).mayRead(email), "the owner reads his email")
        assert(s.on(member, State.Existing).mayRead(email))
        val cond = s.condition(email)                               // generic, default mode
        assertEquals(s.condition(email, Mode.Read).render, cond.render)
        db.session:
          val found = Session.current.query[KitMemberRow].withPred(PolicyConditions.pred(cond)).list.map(_.id.get)
          assert(found.contains(ann), cond.render)
      c.inRequest:
        val s = c.select[PolicySession].get
        assert(!s.on(member).mayRead(PropertyPath[KitMemberRow](_.email)), "a new request, an anonymous caller")
    }
