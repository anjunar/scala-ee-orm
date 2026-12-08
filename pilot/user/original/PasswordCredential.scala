package com.anjunar.stack.user

import jakarta.persistence.EntityManager
import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import jakarta.persistence.{Column, DiscriminatorValue, Entity}
import jakarta.validation.constraints.{NotBlank, Size}
import scala.compiletime.uninitialized

@Entity
@SchemaId("5518f4c4")
@DiscriminatorValue("PasswordCredential")
class PasswordCredential extends Credential {

  // Not `nullable = false`: this column belongs only to PasswordCredential rows of the shared single-table
  // hierarchy and stays null for TwitchCredential/WebAuthnCredential rows (see WebAuthnCredential's counter).
  @NotBlank
  @Size(min = 8, max = 256)
  @Column(length = 256)
  @SchemaId("55d795a0")
  var password: String = uninitialized

}

object PasswordCredential {
  def uniqueForReset(email: String)(using entityManager: EntityManager): Option[PasswordCredential] = {
    val matches =
      entityManager
        .createQuery(
          "select distinct c from PasswordCredential c join fetch c.email e join fetch e.user where lower(e.value) = :email",
          classOf[PasswordCredential]
        )
        .setParameter("email", email)
        .getResultList
    if (matches.size() == 1)
      Some(matches.get(0))
    else
      None
  }

}
