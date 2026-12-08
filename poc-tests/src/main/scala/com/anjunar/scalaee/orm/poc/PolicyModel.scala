package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.policy.OrmReferences
import com.anjunar.scalaee.property.Property
import com.anjunar.scalaee.property.policy.{Managed, Policy, PolicyDsl}
import com.anjunar.scalaee.property.policy.testkit.KitCaller
import com.anjunar.scalaee.property.resolution.PropertyResolver

// Property Policy's phase PP4 on the ORM (docs/pp4/report.md): the conformance kit's model as ORM aggregates. A
// member owns himself, his profile is an owned to-one entity, a group belongs to the member its leader references.
// The member names are the kit's, so that the kit's paths resolve over these mappings.

@Table("kit_member")
final class KitMemberRow extends Root:
  val nickName  = Property("")
  val birthDate = Property("")
  val email     = Property("")
  val profile   = Property(Option.empty[KitProfileRow])

final class KitProfileRow extends Entity:
  val firstName = Property("")
  val motto     = Property("")

@Table("kit_group")
final class KitGroupRow extends Root:
  val leader = Property(Ref.empty[KitMemberRow])
  val name   = Property("")
  val budget = Property(0L)

// The policy over these classes (policy PP4; PolicySuite, PolicyCdiSuite), with `Ref` as its reference wrapper (5.8).

/** The vocabulary: the kit's caller, its principal the member's id. */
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

  /** Built once, on first use. */
  val policy: Policy[KitCaller, UUID] = build()
