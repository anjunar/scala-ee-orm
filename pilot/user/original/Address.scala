package com.anjunar.stack.user

import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import com.anjunar.stack.platform.entity.{AbstractEntity, AbstractEntitySchema}
import com.anjunar.json.mapper.provider.{EntityProvider, OwnerProvider}
import com.anjunar.json.mapper.schema.{EntitySchema, SchemaProvider}
import com.anjunar.stack.platform.RuntimeContext
import com.anjunar.stack.user.Address.Schema
import jakarta.json.bind.annotation.JsonbProperty
import jakarta.persistence.{Column, Entity, FetchType, OneToOne, Table}
import jakarta.validation.constraints.{NotBlank, Size}

import scala.compiletime.uninitialized

@Entity
@SchemaId("4b69617a")
@Table(name = "Core#Address")
class Address extends AbstractEntity, OwnerProvider {

  @NotBlank
  @Size(min = 2, max = 80)
  @Column(nullable = false, length = 80)
  @SchemaId("4cc6721f")
  @JsonbProperty
  var street: String = uninitialized

  @NotBlank
  @Size(min = 1, max = 80)
  @Column(nullable = false, length = 80)
  @SchemaId("4dc0d8d8")
  @JsonbProperty
  var number: String = uninitialized

  @NotBlank
  @Size(min = 5, max = 5)
  @Column(name = "zip_code", nullable = false, length = 5)
  @SchemaId("4f229be7")
  @JsonbProperty
  var zipCode: String = uninitialized

  @NotBlank
  @Size(min = 2, max = 80)
  @Column(nullable = false, length = 80)
  @SchemaId("4f9ebe55")
  @JsonbProperty
  var country: String = uninitialized

  @OneToOne(optional = false, mappedBy = "address", fetch = FetchType.LAZY, targetEntity = classOf[User])
  @SchemaId("5000cdc1")
  var user: User = uninitialized

  override def owner(): EntityProvider = user.owner()

}

object Address extends SchemaProvider[Schema] {

  class Schema extends AbstractEntitySchema[Address](RuntimeContext.entityManager()) {
    @JsonbProperty
    val street = property(_.street, classOf[ManagedRule[Address]])
    @JsonbProperty
    val number = property(_.number, classOf[ManagedRule[Address]])
    @JsonbProperty
    val zipCode = property(_.zipCode, classOf[ManagedRule[Address]])
    @JsonbProperty
    val country = property(_.country, classOf[ManagedRule[Address]])
  }

}
