package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property}
import com.anjunar.scalaee.validation.Valid
import com.anjunar.scalaee.validation.constraints.{Min, NotBlank, Size}

// Phase 4 (docs/phase4/report.md): an aggregate with Scala EE Validation's constraints, for the ORM's validation hook
// (8.3): a root, its owned list cascaded with @Valid, and a reference that validation must not follow.

@Table("v_team")
final class VTeam extends Root:
  @NotBlank @Size(max = 20) val name = Property("")
  @Valid val members                 = ListProperty[VMember]()
  @Valid val sponsor                 = Property(Ref.empty[Manufacturer])

@Table("v_member")
final class VMember extends Entity:
  @NotBlank val nick = Property("")
  @Min(0) val score  = Property(0)
