package com.anjunar.scalaee.orm.poc

import java.time.{Instant, LocalDate, LocalDateTime}

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property, SetProperty}

// WP22 (docs/wp22/report.md): the query language covers what the stack still wrote as SQL.

/** A page visit of a session: numbered within it, with times of every kind (G1, G3, G4, G11). */
@Table("wp22_visit")
final class W22Visit extends Root:
  val session   = Property("")
  val number    = Property(0)
  val path      = Property("")
  val startedAt = Property(Instant.EPOCH)
  val endedAt   = Property(Option.empty[Instant])
  val day       = Property(LocalDate.of(2000, 1, 1))
  val at        = Property(LocalDateTime.of(2000, 1, 1, 0, 0))
  val amount    = Property(BigDecimal(0))

/** A report on a visit, another root that refers to it (G4). */
@Table("wp22_report")
final class W22Report extends Root:
  val visit    = Property(Ref.empty[W22Visit])
  val resolved = Property(false)

@Table("wp22_tag")
final class W22Tag extends Root:
  val slug = Property("")

/** A post with localized texts (G6), a many-to-many member and an owned list (G7). */
@Table("wp22_post")
final class W22Post extends Root:
  val slug = Property("")
  @Localized val title  = Property("")
  @Localized val teaser = Property(Option.empty[String])
  val tags  = SetProperty[Ref[W22Tag]]()
  val lines = ListProperty[W22Line]()

@Table("wp22_line")
final class W22Line extends Entity:
  val label = Property("")
