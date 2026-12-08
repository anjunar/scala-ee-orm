package com.anjunar.scalaee.orm.pilot.user

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

/** The column is nullable by itself: a variant's member is (3.5), so the application's comment on it is the ORM's rule. */
@SchemaId("5518f4c4") @Discriminator("PasswordCredential")
final class PasswordCredential extends Credential:
  @SchemaId("55d795a0") @Column(length = 256) val password = Property("")

object PasswordCredential:
  /** The one password credential of an address, for a reset; none if the address is ambiguous. */
  def uniqueForReset(email: String)(using s: Session): Option[(User, PasswordCredential)] =
    val matches = EMail.withSignInCredentials(email).flatMap { (u, e) =>
      e.credentials.iterator.collect { case c: PasswordCredential => (u, c) }
    }
    Option.when(matches.size == 1)(matches.head)
