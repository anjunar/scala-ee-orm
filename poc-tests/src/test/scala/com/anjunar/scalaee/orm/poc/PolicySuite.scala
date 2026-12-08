package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.policy.{OrmReferences, PolicyConditions, PolicySharings, SharingRow}
import com.anjunar.scalaee.property.path.PropertyPath
import com.anjunar.scalaee.property.policy.*
import com.anjunar.scalaee.property.policy.testkit.*
import com.anjunar.scalaee.property.policy.testkit.model.*
import com.anjunar.scalaee.property.resolution.PropertyResolver
import com.anjunar.scalaee.reflection.Reflection

/** The kit's worlds stored as ORM aggregates, its conditions run as predicates of ORM queries (policy 9.4, 9.5). */
final class OrmKitAdapter(db: Database) extends ConditionAdapter:
  def store(world: KitWorld): Unit = db.session:
    val s = Session.current
    s.deleteMatching[KitGroupRow](raw(sql"true"))
    s.deleteMatching[KitMemberRow](raw(sql"true"))
    s.deleteMatching[SharingRow](raw(sql"true"))
    s.saveAll(world.members.map { m =>
      val r = KitMemberRow()
      r.id.set(m.id.get); r.nickName.set(m.nickName.get); r.birthDate.set(m.birthDate.get); r.email.set(m.email.get)
      Option(m.profile.get).foreach { p =>
        val x = KitProfileRow(); x.firstName.set(p.firstName.get); x.motto.set(p.motto.get); r.profile.set(Some(x))
      }
      r
    })
    s.saveAll(world.groups.map { g =>
      val r = KitGroupRow()
      r.id.set(g.id.get); r.name.set(g.name.get); r.budget.set(g.budget.get)
      Option(g.leader.get).foreach(l => r.leader.set(Ref[KitMemberRow](l.refId)))
      r
    })
    s.saveAll(world.sharings.toVector.map { (k, v) =>
      val r = SharingRow()
      r.id.set(PolicySharings.idOf(k.owner, k.setting)); r.owner.set(k.owner); r.setting.set(k.setting)
      r.everyone.set(v.everyone); v.principals.foreach(r.principals.add)
      r
    })

  def select[E](root: KitRoot[E], condition: Condition[E]): Set[UUID] = db.session:
    val s = Session.current
    root match
      case KitRoot.Members =>
        s.query[KitMemberRow].withPred(PolicyConditions.pred(db.mappingOf(Reflection.of[KitMemberRow]), condition)).list.map(_.id.get).toSet
      case KitRoot.Groups =>
        s.query[KitGroupRow].withPred(PolicyConditions.pred(db.mappingOf(Reflection.of[KitGroupRow]), condition)).list.map(_.id.get).toSet

  val sharings: FactLoader[SharingKey[UUID], Sharing[UUID]] = new FactLoader[SharingKey[UUID], Sharing[UUID]]:
    def load(questions: Set[SharingKey[UUID]]): Map[SharingKey[UUID], Sharing[UUID]] =
      db.session(PolicySharings.loader.load(questions))

/** A policy over the ORM's own classes, with `Ref` as its reference wrapper (5.8). */
object RowAccess extends PolicyDsl[KitCaller, UUID]:
  def principal(caller: KitCaller): Option[UUID] = caller.member
  val administrator = caller("administrator")(_.administrator)

object RowPolicy:
  import RowAccess.*
  val nickName = Managed("nickName", public = true)

  val members = rules[KitMemberRow] { m =>
    ownedBy(m.id)
    readable(m.id); readable(m.version)
    readable(m.nickName, managed(nickName)); writable(m.nickName, owner)
    readable(m.birthDate, owner); readable(m.email, owner || administrator)
    readable(m.profile)
  }
  val profiles = rules[KitProfileRow] { p => readable(p.id); readable(p.firstName, owner); readable(p.motto) }
  val groups = rules[KitGroupRow] { g =>
    ownedBy(g.leader.get.id)                       // the reference's own id: no load (5.8, A-PP9)
    readable(g.id); readable(g.version)
    readable(g.leader); readable(g.name, owner || administrator); readable(g.budget, owner)
  }

  def build(): Policy[KitCaller, UUID] =
    Policy.build(PropertyResolver(), RowAccess, OrmReferences)(members, profiles, groups)

/** Property Policy's PP4 on the ORM (docs/policy/report.md): the adapter passes the conformance kit against PostgreSQL
  * 19 (A-PP7), the owner through a `Ref` is read without a load (A-PP9), and the store answers in one statement.
  */
class PolicySuite extends LabSuite:

  override def beforeAll(): Unit =
    super.beforeAll()
    db.recreateSchema(Reflection.of[KitMemberRow], Reflection.of[KitGroupRow], Reflection.of[SharingRow])

  test("A-PP7: the ORM's adapter passes the policy's conformance kit against PostgreSQL 19"):
    val r = PolicyKit.check(OrmKitAdapter(db))
    println(s"[policy kit] ${r.summary(10)}")
    assert(r.passed, r.summary(10))
    assertEquals(r.seeds, 30)
    assert(r.exact > 0 && r.strict > 0 && r.rows > 10000, r.summary())

  test("the store: one statement per prepare, share, unshare, a principal removed"):
    val (ann, bob, cid) = (UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
    db.session:
      val s = Session.current
      PolicySharings.share(ann, "nickName", Sharing(false, Set(bob, cid)))
      PolicySharings.share(ann, "email", Sharing(true, Set.empty))
      PolicySharings.share(bob, "nickName", Sharing(false, Set(cid)))
      PolicySharings.share(ann, "nickName", Sharing(false, Set(bob)))      // replaced
      val before = s.statementCount
      val got = PolicySharings.loader.load(Set(SharingKey(ann, "nickName"), SharingKey(ann, "email"), SharingKey(cid, "nickName")))
      assertEquals(s.statementCount - before, 1)
      assertEquals(got, Map(SharingKey(ann, "nickName") -> Sharing(false, Set(bob)), SharingKey(ann, "email") -> Sharing(true, Set.empty[UUID])))
      assertEquals(PolicySharings.removePrincipal(cid), 1)
      PolicySharings.unshare(ann, "email")
    db.session:
      val got = PolicySharings.loader.load(Set(SharingKey(ann, "email"), SharingKey(bob, "nickName")))
      assertEquals(got, Map(SharingKey(bob, "nickName") -> Sharing(false, Set.empty[UUID])))
    assertEquals(PolicySharings.idOf(ann, "x"), UUID.nameUUIDFromBytes(s"scala-ee-orm-policy:$ann:x".getBytes("UTF-8")),
      "the portable MD5 agrees with the JVM's")
    for n <- Seq("", "a", "x" * 10, "x" * 15, "x" * 16, "x" * 24, "x" * 200, "00fc00df") do
      assertEquals(PolicySharings.idOf(ann, n), UUID.nameUUIDFromBytes(s"scala-ee-orm-policy:$ann:$n".getBytes("UTF-8")), n)

  test("A-PP9 and 5.8: the owner through a Ref is read without a load; a search finds by what the caller may read"):
    val policy = RowPolicy.build()
    val (ann, bob) = (UUID.randomUUID(), UUID.randomUUID())
    val g = db.session:
      val s = Session.current
      val a = KitMemberRow(); a.id.set(ann); a.nickName.set("ann-p"); s.save(a)
      val b = KitMemberRow(); b.id.set(bob); b.nickName.set("bob-p"); s.save(b)
      PolicySharings.share(bob, "nickName", Sharing(false, Set.empty))   // bob shows his nickName to nobody
      val g = KitGroupRow(); g.name.set("ann's"); g.leader.set(Ref.of(a)); s.save(g)
      g.id.get
    db.session:
      val s     = Session.current
      val group = s.get[KitGroupRow](g)
      val n     = s.statementCount
      val asAnn = policy.session(KitCaller("ann", Some(ann))).using(RowAccess.sharing, PolicySharings.loader)
      val d     = asAnn.on(group)
      val name  = Reflection.of[KitGroupRow]
      assert(d.mayRead(policy.resolver.resolve(name).property("name").get), "Ann leads the group: its owner")
      assertEquals(s.statementCount, n, "no statement: the leader's id is the reference's, not loaded (A-PP9)")
      assert(!group.leader.get.isLoaded)
      // a search: members whose nickName an anonymous caller may read, as one query
      val anon = policy.session(KitCaller("anonymous", None)).using(RowAccess.sharing, PolicySharings.loader)
      val c    = anon.condition(PropertyPath[KitMemberRow](_.nickName))
      val found = s.query[KitMemberRow].withPred(PolicyConditions.pred(c)).where(m => m.nickName like "%-p").list.map(_.nickName.get).toSet
      assertEquals(found, Set("ann-p"), c.render)
      // the owner of a group, through the reference, as the foreign key: no join
      val owner = asAnn.condition(PropertyPath[KitGroupRow](_.name))
      val sql   = s.query[KitGroupRow].withPred(PolicyConditions.pred(owner)).compiled.sql
      assert(!sql.contains("join"), sql)
      assertEquals(s.query[KitGroupRow].withPred(PolicyConditions.pred(owner)).list.map(_.id.get), Vector(g))
