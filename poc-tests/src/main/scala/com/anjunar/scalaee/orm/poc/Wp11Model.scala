package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property, SetProperty}

// WP11 (docs/wp11/report.md): many-to-many members, SetProperty[Ref[T]] in link tables of the owner's aggregate.

@Table("wp11_role")
final class W11Role extends Root:
  val name = Property("")

/** Links on a root (default names and `@JoinTable`'s) and on an owned entity. */
@Table("wp11_account")
final class W11Account extends Root:
  val name = Property("")
  @BatchSize(4) val roles = SetProperty[Ref[W11Role]]()
  @JoinTable("wp11_membership", ownerColumn = "member", targetColumn = "role") val memberships = SetProperty[Ref[W11Role]]()
  val keys = ListProperty[W11Key]()

@Table("wp11_key")
final class W11Key extends Entity:
  val label = Property("")
  val roles = SetProperty[Ref[W11Role]]()

/** A tenant's aggregate linking a tenant's roots. */
@Table("wp11_tag") @TenantScoped
final class W11Tag extends Root:
  val name = Property("")

@Table("wp11_doc") @TenantScoped
final class W11Doc extends Root:
  val title = Property("")
  val tags  = SetProperty[Ref[W11Tag]]()

/** Refused: a set has no order (WP11b). */
final class BadRefList extends Root:
  @OrderColumn("pos") val roles = SetProperty[Ref[W11Role]]()

/** WP11b: an ordered list of references to roots of its own type, as the stack's `Support#RequirementRelated`. */
@Table("wp11b_draft")
final class W11bDraft extends Root:
  val title = Property("")
  @BatchSize(4) @JoinTable("wp11b_related", ownerColumn = "draft_id", targetColumn = "related_id")
  val related = ListProperty[Ref[W11bDraft]]()
  val sections = ListProperty[W11bSection]()

/** An owned entity's ordered list, with its own position column. */
@Table("wp11b_section")
final class W11bSection extends Entity:
  val label = Property("")
  @OrderColumn("idx") val roles = ListProperty[Ref[W11Role]]()
