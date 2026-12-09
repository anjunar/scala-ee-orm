package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property, SetProperty}

// WP19 (docs/wp19/report.md, A-O11, F-UP8, D-S1): what the architecture names and the code lacked.

@Table("w19_owner")
final class W19Owner extends Root:
  val name = Property("")

/** `@Required` on a reference and an option; an owned set ordered by `@OrderBy`; an owned list whose owner key is named
  * by `@Column` (F-UP8); a set of references ordered by the target's member.
  */
@Table("w19_account")
final class W19Account extends Root:
  @Required val owner = Property(Ref.empty[W19Owner])
  @Required val note  = Property(Option.empty[String])
  @OrderBy("rank desc, label") val slots = SetProperty[W19Slot]()
  @Column("account_key") val items = ListProperty[W19Item]()
  @OrderBy("name desc") val watchers = SetProperty[Ref[W19Owner]]()

@Table("w19_slot")
final class W19Slot extends Entity:
  val label = Property("")
  val rank  = Property(0)
  @Required val tag = Property(Option.empty[String])

@Table("w19_item")
final class W19Item extends Entity:
  val label = Property("")

/** D-S1: plain ids of entities another aggregate owns, kept by foreign keys. */
@Table("w19_token")
final class W19Token extends Root:
  val account = Property(Ref.empty[W19Account])
  @References(classOf[W19Slot], OnDelete.Cascade) val slot = Property(new UUID(0, 0))
  @References(classOf[W19Item]) val item = Property(Option.empty[UUID])

/** Refused: `@Required` on a member that always holds a value. */
final class BadW19Required extends Root:
  @Required val count = Property(0)

/** Refused: `@OrderBy` on a list. */
final class BadW19ListOrder extends Root:
  @OrderBy("label") val items = ListProperty[W19Item]()

/** Refused: `@OrderBy` naming no member. */
final class BadW19Unknown extends Root:
  @OrderBy("nope") val slots = SetProperty[W19Slot]()

/** Refused: `@References` on a text member. */
final class BadW19References extends Root:
  @References(classOf[W19Slot]) val slot = Property("")