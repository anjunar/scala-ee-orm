package com.anjunar.scalaee.orm.pilot.user

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

/** A stand-in of `features/google`'s `GoogleCredential` (not a file of the user feature): the third credential key of
  * `Core#Credential`, `uq_credential_tenant_google_subject` (WP13, F-UP6). Google identifies an account by its subject.
  */
@SchemaId("c049be39") @Discriminator("GoogleCredential")
final class GoogleCredential extends Credential:
  override def signInMethod: String = "Google"

  @SchemaId("19e514a4") @Column(length = 255) @Unique val googleSubject = Property("")