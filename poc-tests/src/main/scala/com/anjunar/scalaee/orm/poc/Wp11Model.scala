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

/** Refused: references in a list. */
final class BadRefList extends Root:
  val roles = ListProperty[Ref[W11Role]]()
