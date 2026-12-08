package com.anjunar.scalaee.orm.pilot.user

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.pilot.user.platform.Rows
import com.anjunar.scalaee.property.Property

/** `publicKey` is a byte array in the application, `bytea`; the ORM has no codec for it (A-O2, F-UP4), so the pilot keeps
  * it as Base64 text. The boxed `Long`s are `Option[Long]`: a variant's column is nullable by itself (3.5).
  */
@SchemaId("5778869d") @Discriminator("WebAuthnCredential")
final class WebAuthnCredential extends Credential:
  @SchemaId("57ea2841") @Column("credential_id") val credentialId = Property("")
  @SchemaId("58790970") val publicKey          = Property("")
  @SchemaId("5a7f35ca") val publicKeyAlgorithm = Property(Option.empty[Long])
  @SchemaId("5aab13d9") val counter            = Property(Option.empty[Long])
  @SchemaId("5b94282c") val aaguid             = Property(new UUID(0L, 0L))

object WebAuthnCredential:
  /** Whether an authenticator already registered this credential id on this site. */
  def registered(credentialId: String)(using s: Session): Boolean =
    s.rows(
      sql"""select 1 as hit from "Core#Credential" c where c.dtype = 'WebAuthnCredential' and c.credential_id = ${credentialId} limit 1"""
        .from[User]
    ).nonEmpty

  /** The credential that signs in `email`, only ever the one bound to that address. */
  def forSignIn(credentialId: String, email: String)(using s: Session): Option[(User, WebAuthnCredential)] =
    EMail.withSignInCredentials(email).iterator.flatMap { (u, e) =>
      e.credentials.iterator.collect { case c: WebAuthnCredential if c.credentialId.get == credentialId => (u, c) }
    }.nextOption()

  def findByEmail(email: String)(using s: Session): Vector[WebAuthnCredential] =
    EMail.withSignInCredentials(email).flatMap((_, e) => e.credentials.iterator.collect { case c: WebAuthnCredential => c })
