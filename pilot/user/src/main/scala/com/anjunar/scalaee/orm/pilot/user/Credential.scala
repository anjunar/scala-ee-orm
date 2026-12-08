package com.anjunar.scalaee.orm.pilot.user

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.pilot.user.platform.Rows
import com.anjunar.scalaee.property.{Property, SetProperty}

/** A way to sign in, owned by an e-mail address: one table for every kind, told apart by `dtype` (3.5), the values the
  * application's (the simple names). Its unique keys per site (Google subject, Twitch user, WebAuthn id) are `@Unique` on the
  * variants' members since 1.1 (WP13, F-UP6): one key of the shared table each, led by the tenant.
  *
  * `roles` is a many-to-many (`@ManyToMany` to `Role` in the application): since 1.1 (WP11, A-O1, F-UP2) a
  * `SetProperty[Ref[Role]]` in the application's join table, by its names. The ORM's link table of a site's aggregate
  * also carries the tenant column, which Hibernate's has not (WP18 fills it from the owner).
  */
@Table("Core#Credential") @SchemaId("50990b1d") @Discriminator(column = "dtype")
abstract class Credential extends Entity:
  /** Derived: the ORM leaves a parameterless `def` alone (WP12, F-UP17). */
  def signInMethod: String = "Other"

  @SchemaId("52e81698") val authenticationVersion = Property(0L)
  @SchemaId("54375909") @JoinTable("Core#Credential_Core#Role", ownerColumn = "Credential_id", targetColumn = "roles_id")
  val roles = SetProperty[Ref[Role]]()

object Credential:
  /** How many credentials grant the role: the rows of the link table, which belongs to the account's aggregate (read
    * through the site like its other tables, 8.1). The query language counts roots, not owned entities (F-UP9).
    */
  def countByRole(role: String)(using s: Session): Long =
    val id = Role.named(role).id.get
    s.rows(sql"""select count(*) as n from "Core#Credential_Core#Role" k where k.roles_id = ${id}::uuid""".from[User]).map(Rows.long(_, "n")).head
