package com.anjunar.stack.user

import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import com.anjunar.stack.platform.entity.AbstractEntity
import com.anjunar.json.mapper.provider.{EntityProvider, OwnerProvider}
import com.anjunar.json.mapper.schema.{EntitySchema, SchemaProvider}
import jakarta.json.bind.annotation.JsonbProperty
import jakarta.persistence.{Column, Entity, FetchType, OneToOne, Table}
import jakarta.validation.constraints.{NotBlank, NotNull, Size}

import java.time.LocalDate
import scala.compiletime.uninitialized
import com.anjunar.stack.platform.RuntimeContext
import com.anjunar.stack.user.UserInfo.Schema

@Entity
@SchemaId("67f61d58")
@Table(name = "Core#UserInfo")
class UserInfo extends AbstractEntity, OwnerProvider {

  @NotBlank
  @Size(min = 2, max = 80)
  @Column(name = "first_name", nullable = false, length = 80)
  @SchemaId("685bcd50")
  @JsonbProperty
  var firstName: String = uninitialized

  @NotBlank
  @Size(min = 2, max = 80)
  @Column(name = "last_name", nullable = false, length = 80)
  @SchemaId("69ed1364")
  @JsonbProperty
  var lastName: String = uninitialized

  @NotNull
  @Column(name = "birth_date", nullable = false)
  @SchemaId("6b86ba11")
  @JsonbProperty
  var birthDate: LocalDate = uninitialized

  @OneToOne(optional = false, mappedBy = "info", fetch = FetchType.LAZY)
  @SchemaId("6c7401d8")
  var user: User = uninitialized

  override def owner(): EntityProvider = user.owner()

}

object UserInfo extends SchemaProvider[Schema] {

  class Schema extends EntitySchema[UserInfo](RuntimeContext.entityManager()) {
    @JsonbProperty
    val id = property(_.id, classOf[ManagedRule[UserInfo]])
    @JsonbProperty
    val firstName = property(_.firstName, classOf[ManagedRule[UserInfo]])
    @JsonbProperty
    val lastName = property(_.lastName, classOf[ManagedRule[UserInfo]])
    @JsonbProperty
    val birthDate = property(_.birthDate, classOf[ManagedRule[UserInfo]])
  }

}
