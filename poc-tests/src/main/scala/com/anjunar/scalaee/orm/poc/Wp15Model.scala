package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property}

// WP15 (docs/wp15/report.md): row locks on queries and loads, as the stack's workers take work.

/** A job a worker takes: the next ready one by priority, as mail's "next ready message … for update skip locked". */
@Table("wp15_job")
final class W15Job extends Root:
  val name     = Property("")
  val ready    = Property(true)
  val priority = Property(0)
  val takenBy  = Property("")
  val steps    = ListProperty[W15Step]()

@Table("wp15_step")
final class W15Step extends Entity:
  val label = Property("")