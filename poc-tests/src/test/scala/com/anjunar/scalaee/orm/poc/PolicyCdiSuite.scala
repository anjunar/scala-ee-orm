package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.cdi.testkit.{CdiTestKit, TestContainer}
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.cdi.OrmExtension
import com.anjunar.scalaee.orm.policy.{PolicyConditions, PolicySharings, SharingRow}
import com.anjunar.scalaee.property.path.PropertyPath
import com.anjunar.scalaee.property.policy.{Mode, PolicySession, Sharing, State}
import com.anjunar.scalaee.property.policy.cdi.{PolicyCaller, RequestPolicyCaller}
import com.anjunar.scalaee.property.policy.testkit.KitCaller
import com.anjunar.scalaee.reflection.Reflection

/** Property Policy on Scala EE CDI (A-PP3; docs/pp4/report.md), since 1.1 through `scala-ee-property-policy-cdi`: its
  * `PolicyCaller` and request-scoped `PolicySession` behind their traits' client proxies, generic methods and default
  * arguments included; the ORM's store of sharings as the session's facts (`OrmSharingFacts`) over the request's
  * `CurrentSession`.
  */
class PolicyCdiSuite extends LabSuite:

  override def beforeAll(): Unit =
    super.beforeAll()
    db.recreateSchema(Reflection.of[KitMemberRow], Reflection.of[KitGroupRow], Reflection.of[SharingRow])

  private def described(fullName: String) =
    Reflection.registry.find(fullName).getOrElse(throw new IllegalStateException("not described: " + fullName))

  private def kit(beans: String*) =
    OrmDatabases.source = source
    val module = Seq(Reflection.of[RequestPolicyCaller], described("com.anjunar.scalaee.property.policy.cdi.PolicyBeans"))
    CdiTestKit.of((module ++ ("OrmDatabases" +: beans).map(n => described("com.anjunar.scalaee.orm.poc." + n)))*)
      .extensions(OrmExtension())

  private def member(nick: String): KitMemberRow = db.session:
    val m = KitMemberRow(); m.id.set(UUID.randomUUID()); m.nickName.set(nick); m.email.set(nick + "@example.org")
    Session.current.save(m)
    m

  private def signIn(c: TestContainer, who: Option[UUID]): Unit =
    c.select[PolicyCaller].get.set(KitCaller(who.fold("anonymous")(_.toString), who))

  /** The throwable or one of its causes whose message contains `text`. */
  private def causedBy(t: Throwable, text: String): Boolean =
    Iterator.iterate(t)(_.getCause).takeWhile(_ != null).exists(c => String.valueOf(c.getMessage).contains(text))

  test("A-PP3: a request-scoped PolicySession through its client proxy, generic methods and default arguments included"):
    val ann = member("ann-cdi")
    kit("RowPolicyBeans", "RowSharings").run { c =>
      c.inRequest:
        signIn(c, Some(ann.id.get))
        val s = c.select[PolicySession].get
        assert(!s.getClass.getName.contains("SessionImpl"), s"a client proxy, not the session itself: ${s.getClass.getName}")
        val email = PropertyPath[KitMemberRow](_.email)
        // defaults (state, owner) and a generic method through the proxy
        assert(s.on(ann).mayRead(email), "the owner reads his email")
        assert(s.on(ann, State.Existing).mayRead(email))
        val cond = s.condition(email)                               // generic, default mode
        assertEquals(s.condition(email, Mode.Read).render, cond.render)
        db.session:
          val found = Session.current.query[KitMemberRow].withPred(PolicyConditions.pred(cond)).list.map(_.id.get)
          assert(found.contains(ann.id.get), cond.render)
      c.inRequest:
        signIn(c, None)
        val s = c.select[PolicySession].get
        assert(!s.on(ann).mayRead(PropertyPath[KitMemberRow](_.email)), "a new request, an anonymous caller")
    }

  test("the ORM's sharings as the session's facts: read through the request's session"):
    val (ann, bob) = (member("ann-share"), member("bob-share"))
    val nick       = PropertyPath[KitMemberRow](_.nickName)
    def bobSees(): Boolean =
      var sees = false
      kit("RowPolicyBeans", "RowSharings").run { c =>
        c.inRequest:
          signIn(c, Some(bob.id.get))
          val s = c.select[PolicySession].get
          s.prepare(ann)
          sees = s.on(ann).mayRead(nick)
      }
      sees
    assert(bobSees(), "the nickname is public until its owner decides")
    db.session(PolicySharings.share(ann.id.get, "nickName", Sharing(false, Set.empty)))
    assert(!bobSees(), "shared with nobody")
    db.session(PolicySharings.share(ann.id.get, "nickName", Sharing(false, Set(bob.id.get))))
    assert(bobSees(), "shared with bob")

  test("without the ORM's PolicyFacts bean the session has no loader for the fact sharing"):
    val (ann, bob) = (member("ann-none"), member("bob-none"))
    kit("RowPolicyBeans").run { c =>
      c.inRequest:
        signIn(c, Some(bob.id.get))
        val e = intercept[Exception](c.select[PolicySession].get.prepare(ann))
        assert(causedBy(e, "no loader for the fact sharing"), e.toString)
    }