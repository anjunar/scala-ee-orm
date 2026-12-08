package com.anjunar.scalaee.orm.pilot.user

import java.util.Locale

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{Property, SetProperty}

/** An address of an account with the credentials that sign in through it: owned by the user, owning its credentials
  * (3.1 rule 4). `value` is unique per site (`uq_email_tenant_value`, `@Unique` since 1.1, WP13, F-UP6). The key to the user is the ORM's
  * `user_id`; the `user` back-pointer waits for `@Owner` (F-UP13).
  */
@Table("Core#Email") @SchemaId("5bafa1db")
final class EMail extends Entity:
  @SchemaId("5c89c831") @Column(length = 255) @Unique val value = Property("")
  @SchemaId("5d3d2090") val credentials = SetProperty[Credential]()

object EMail:
  def canonical(value: String): String = Option(value).map(_.trim.toLowerCase(Locale.ROOT)).getOrElse("")

  /** The application queries the address itself; an owned entity is reached through its root (F-UP12): the accounts that
    * hold the address, then the address in each.
    */
  def withSignInCredentials(address: String)(using s: Session): Vector[(User, EMail)] =
    val key = canonical(address)
    s.query[User].where(u => exists(lower(u.emails.each.value.col) === key)).list
      .flatMap(u => u.emails.iterator.filter(e => canonical(e.value.get) == key).map(u -> _))

  def findCanonical(value: String)(using s: Session): Option[(User, EMail)] = withSignInCredentials(value).headOption
