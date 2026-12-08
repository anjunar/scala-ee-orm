package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

// WP13 (docs/wp13/report.md): unique keys, composite indexes, sizes, stable ids of the inherited key columns.

/** A base as the stack's AbstractEntity: the stable ids of the id and version columns it inherits from Root. */
@SchemaIds(id = "wp13.id", version = "wp13.version")
abstract class W13Base extends Root

/** A tenant's account: unique keys within the tenant (single and composite), a composite index, sizes. */
@Table("wp13_account") @TenantScoped
@Unique("", "provider", "subject")
@Index("wp13_account_purpose_hash_idx", "purpose", "secretHash")
final class W13Account extends W13Base:
  @Unique val email                          = Property("")
  @Unique("wp13_account_nick_key") @Column(length = 40) val nickName = Property("")
  val provider                               = Property("")
  val subject                                = Property(Option.empty[String])
  @UniqueAcrossTenants val purpose          = Property("")
  val secretHash                             = Property("")
  @Column(precision = 10, scale = 2) val balance = Property(BigDecimal(0))
  @Index val createdBy                       = Property("")
  @Index("wp13_account_by_name") @Column("display") val displayName = Property("")

/** No tenant: a unique key on the column alone, a composite unique key of a member and a table column. */
@Table("wp13_code")
@Unique("wp13_code_scope_version_key", "scope", "version")
final class W13Code extends Root:
  @Unique val code = Property("")
  val scope        = Property("")

/** Refused: a class's key names something that is neither a member nor a column. */
@Unique("", "nope")
final class BadW13Member extends Root:
  val name = Property("")

/** Refused: a length on a number. */
final class BadW13Length extends Root:
  @Column(length = 5) val n = Property(0)

/** Refused: a scale beyond the precision. */
final class BadW13Scale extends Root:
  @Column(precision = 2, scale = 3) val d = Property(BigDecimal(0))

/** Refused: a composite key on a member. */
final class BadW13Composite extends Root:
  @Unique("", "other") val name = Property("")
  val other                     = Property("")

/** Refused: two keys of one name. */
final class BadW13Twice extends Root:
  @Unique("same") val a = Property("")
  @Unique("same") val b = Property("")