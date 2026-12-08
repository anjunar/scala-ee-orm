package com.anjunar.stack.user

import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import com.anjunar.stack.platform.entity.AbstractEntity
import com.anjunar.stack.platform.hibernate.RepositoryContext
import jakarta.json.bind.annotation.JsonbProperty
import jakarta.persistence.*
import jakarta.validation.constraints.Size

import scala.compiletime.uninitialized
import java.lang.{Long as JavaLong}
import java.util

@Entity
@SchemaId("50990b1d")
@Inheritance(strategy = InheritanceType.SINGLE_TABLE)
@DiscriminatorColumn(name = "dtype")
@Table(
  name = "Core#Credential",
  uniqueConstraints = Array(
    new UniqueConstraint(name = "uq_credential_tenant_google_subject", columnNames = Array("tenant", "google_subject")),
    new UniqueConstraint(name = "uq_credential_tenant_twitch_user", columnNames = Array("tenant", "twitch_user_id")),
    new UniqueConstraint(name = "uq_credential_tenant_webauthn_id", columnNames = Array("tenant", "credential_id"))
  )
)
class Credential extends AbstractEntity {

  def signInMethod: String = "Other"

  @Column(nullable = false)
  @SchemaId("52e81698")
  var authenticationVersion: Long = 0L

  @ManyToMany(targetEntity = classOf[Role])
  @Size(min = 1, max = 10)
  @SchemaId("54375909")
  @JsonbProperty
  val roles: util.Set[Role] = new util.HashSet[Role]()

  @ManyToOne(optional = false, targetEntity = classOf[EMail])
  @SchemaId("548faba0")
  var email: EMail = uninitialized

}

object Credential extends RepositoryContext[Credential] {
  def countByRole(role: String)(using entityManager: EntityManager): Long = entityManager
    .createQuery(
      "select count(credential) from Credential credential join credential.roles role where role.name = :role",
      classOf[JavaLong]
    )
    .setParameter("role", role)
    .getSingleResult
    .longValue()
}
