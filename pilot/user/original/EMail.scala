package com.anjunar.stack.user

import com.anjunar.json.mapper.schema.{EntitySchema, SchemaProvider}
import jakarta.persistence.UniqueConstraint
import jakarta.persistence.ManyToOne
import jakarta.persistence.OneToMany
import jakarta.persistence.CascadeType
import java.lang.{Boolean as JavaBoolean}
import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import com.anjunar.stack.platform.entity.{AbstractEntity, AbstractEntitySchema}
import com.anjunar.json.mapper.provider.{EntityProvider, OwnerProvider}
import com.anjunar.stack.platform.hibernate.RepositoryContext
import jakarta.persistence.*
import jakarta.validation.constraints.{Email, NotBlank}
import java.util
import scala.jdk.CollectionConverters.*
import com.anjunar.stack.platform.RuntimeContext
import com.anjunar.stack.user.EMail.Schema
import jakarta.persistence.EntityManager
import jakarta.json.bind.annotation.JsonbProperty
import scala.compiletime.uninitialized

@Entity
@SchemaId("5bafa1db")
@Table(
  name = "Core#Email",
  uniqueConstraints = Array(
    new UniqueConstraint(name = "uq_email_tenant_value", columnNames = Array("tenant", "value"))
  )
)
class EMail extends AbstractEntity, OwnerProvider {

  @JsonbProperty
  @Email
  @NotBlank
  @Column(nullable = false)
  @SchemaId("5c89c831")
  var value: String = uninitialized

  @ManyToOne(optional = false)
  @SchemaId("5cdb4c16")
  var user: User = uninitialized

  @OneToMany(
    cascade = Array(CascadeType.ALL),
    orphanRemoval = true,
    mappedBy = "email",
    targetEntity = classOf[Credential]
  )
  @SchemaId("5d3d2090")
  val credentials: util.Set[Credential] = new util.HashSet[Credential]()

  override def owner(): EntityProvider = user.owner()

}

object EMail extends RepositoryContext[EMail] with SchemaProvider[Schema] {
  def withSignInCredentials(address: String)(using entityManager: EntityManager): Vector[EMail] =
    entityManager
      .createQuery(
        "select distinct e from EMail e " + "left join fetch e.user " + "left join fetch e.credentials c " +
          "left join fetch c.roles " + "where lower(e.value) = :value",
        classOf[EMail]
      )
      .setHint("org.hibernate.cacheable", JavaBoolean.TRUE)
      .setHint("org.hibernate.cacheRegion", "security.emailByValue")
      .setParameter("value", EMail.canonical(address))
      .getResultList
      .asScala
      .toVector

  def canonical(value: String): String = Option(value).map(_.trim.toLowerCase(util.Locale.ROOT)).getOrElse("")

  def findCanonical(value: String)(using entityManager: EntityManager): EMail =
    entityManager
      .createQuery("select email from EMail email where lower(email.value) = :value", classOf[EMail])
      .setParameter("value", canonical(value))
      .setMaxResults(1)
      .getResultList
      .asScala
      .headOption
      .orNull

  class Schema extends AbstractEntitySchema[EMail](RuntimeContext.entityManager()) {
    @JsonbProperty
    val value = property(_.value, classOf[PrivateOwnerRule[EMail]])
  }

}
