package com.anjunar.stack.user

import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import com.anjunar.stack.platform.RuntimeContext
import com.anjunar.stack.platform.hibernate.RepositoryContext
import jakarta.persistence.{Column, DiscriminatorValue, Entity}
import jakarta.validation.constraints.{NotBlank, NotNull}

import java.util
import scala.compiletime.uninitialized
import scala.jdk.CollectionConverters.*
import java.lang.{Long as JavaLong}

@Entity
@SchemaId("5778869d")
@DiscriminatorValue("WebAuthnCredential")
class WebAuthnCredential extends Credential {

  /** Base64url id the authenticator chose; unique per site, see [[Credential]]'s table constraints. */
  @NotBlank
  @Column(name = "credential_id")
  @SchemaId("57ea2841")
  var credentialId: String = uninitialized

  @NotNull
  @SchemaId("58790970")
  var publicKey: Array[Byte] = uninitialized

  // Boxed, not primitive: this column is shared by every subtype of the single-table hierarchy and stays null on
  // rows of other subtypes, which a primitive Long can't represent (Hibernate would otherwise guard it with a
  // conditional CHECK constraint tied to the discriminator, which the schema migration tool cannot represent).
  @SchemaId("5a7f35ca")
  var publicKeyAlgorithm: JavaLong = uninitialized

  @SchemaId("5aab13d9")
  var counter: JavaLong = uninitialized

  @NotNull
  @SchemaId("5b94282c")
  var aaguid: util.UUID = uninitialized
}

object WebAuthnCredential extends RepositoryContext[WebAuthnCredential] {

  /**
   * Whether an authenticator already registered this credential id. The id is not secret (sign-in options list it for
   * any email address), so a second registration of it must be refused, or it would shadow the first.
   */
  def registered(credentialId: String): Boolean =
    !RuntimeContext
      .entityManager()
      .createQuery("select c.id from WebAuthnCredential c where c.credentialId = :credentialId", classOf[util.UUID])
      .setParameter("credentialId", credentialId)
      .setMaxResults(1)
      .getResultList
      .isEmpty

  /** The credential that signs in `email`, with everything the session needs; only ever the one bound to that address. */
  def forSignIn(credentialId: String, email: String): Option[WebAuthnCredential] =
    RuntimeContext
      .entityManager()
      .createQuery(
        "select distinct c from WebAuthnCredential c join fetch c.roles join fetch c.email e join fetch e.user " +
          "where c.credentialId = :credentialId and lower(e.value) = :email",
        classOf[WebAuthnCredential]
      )
      .setParameter("credentialId", credentialId)
      .setParameter("email", EMail.canonical(email))
      .getResultList
      .asScala
      .headOption

  def findByEmail(email: String): util.List[WebAuthnCredential] = {
    val entityManager = RuntimeContext.entityManager()

    entityManager
      .createQuery(
        "select c from WebAuthnCredential c join c.email e where lower(e.value) = :email and type(c) = WebAuthnCredential",
        classOf[WebAuthnCredential]
      )
      .setParameter("email", EMail.canonical(email))
      .getResultList
  }
}
