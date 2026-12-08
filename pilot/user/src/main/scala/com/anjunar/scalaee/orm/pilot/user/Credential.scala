package com.anjunar.scalaee.orm.pilot.user

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.pilot.user.platform.Rows
import com.anjunar.scalaee.property.{Property, SetProperty}

/** A way to sign in, owned by an e-mail address: one table for every kind, told apart by `dtype` (3.5), the values the
  * application's (the simple names). Its unique keys per site (Google subject, Twitch user, WebAuthn id) wait for A-O4.
  *
  * `roles` is a many-to-many in the application (`@ManyToMany` to `Role`, a join table). The ORM refuses a
  * `SetProperty[Ref[Role]]` ("no array element type", the reference codec is nullable) and has no link table yet
  * (A-O1, F-UP2): the pilot keeps the role ids, `uuid[]` without a foreign key, and resolves them by a query.
  */
@Table("Core#Credential") @SchemaId("50990b1d") @Discriminator(column = "dtype")
abstract class Credential extends Entity:
  // `()`: a parameterless `def` is read as a plain member and refused, "a plain member is not mapped" (F-UP17, A-O2's
  // `@Transient`)
  def signInMethod(): String = "Other"

  @SchemaId("52e81698") val authenticationVersion = Property(0L)
  @SchemaId("54375909") val roles                 = SetProperty[UUID]()

object Credential:
  /** How many credentials grant the role; a role id inside a `uuid[]` is no path of the query language (A-O8, F-UP9). */
  def countByRole(role: String)(using s: Session): Long =
    val id = Role.named(role).id.get
    s.rows(sql"""select count(*) as n from "Core#Credential" c where ${id}::uuid = any(c.roles)""".from[User]).map(Rows.long(_, "n")).head
