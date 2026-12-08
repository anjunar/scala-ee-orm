package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

// Property Policy's phase PP4 on the ORM (docs/policy/report.md): the conformance kit's model as ORM aggregates. A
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
