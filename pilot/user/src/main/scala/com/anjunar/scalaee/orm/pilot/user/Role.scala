package com.anjunar.scalaee.orm.pilot.user

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.pilot.user.platform.AbstractEntity
import com.anjunar.scalaee.property.Property

/** A role a credential grants. `name` is unique per site: the application's `uq_role_tenant_name`, `@Unique` since 1.1
  * (WP13, A-O4, F-UP6), named as the database has it. Hibernate's second-level cache (`@Cacheable`) has no counterpart
  * (F-UP16).
  */
@Table("Core#Role") @SchemaId("65b5515c")
final class Role extends AbstractEntity:
  @SchemaId("6619bfcf") @Length(80) @Unique val name = Property("")
  @SchemaId("678d4caa") @Length(80) val description = Property("")

object Role:
  /** The application's `Role.query("name" -> …)`. */
  def named(name: String)(using s: Session): Role = s.query[Role].where(_.name === name).one


