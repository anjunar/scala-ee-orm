package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property}

// Mappings ormValidate refuses (docs/phase3/report.md): never part of a schema, only checked.

/** ORM003: a chunk of no owners. */
final class BadBatch extends Root:
  @BatchSize(0)
  val parts = ListProperty[BadPart]()

final class BadPart extends Entity:
  val name = Property("")

/** ORM004: a persistent member that can be replaced. */
final class BadVar extends Root:
  var name = Property("")

/** ORM001: a member type without a column. */
final class BadType extends Root:
  val when = Property(new java.util.Date())

/** `@Localized` on a member not stored as text (WP2, D-I4): ORM008. */
final class BadLocalized extends Root:
  @Localized val count = Property(0)

/** The migration options a build's `ormMigrationPreview` plans with (1.1, WP4): `ormMigrationSettings` names it. */
object Wp4Settings extends com.anjunar.scalaee.orm.ddl.MigrationSettings:
  def options: com.anjunar.scalaee.orm.ddl.MigrationOptions = com.anjunar.scalaee.orm.ddl.MigrationOptions(approvals = Set("drop column"))
