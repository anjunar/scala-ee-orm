package com.anjunar.stack.user

import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import com.anjunar.stack.platform.entity.AbstractEntity
import com.anjunar.stack.platform.hibernate.RepositoryContext
import jakarta.json.bind.annotation.JsonbProperty
import jakarta.persistence.{Cacheable, Column, Entity, Table, UniqueConstraint}
import jakarta.validation.constraints.{NotBlank, Size}
import org.hibernate.annotations.CacheConcurrencyStrategy

import scala.compiletime.uninitialized
import org.hibernate.annotations.Cache

@Entity
@SchemaId("65b5515c")
@Table(
  name = "Core#Role",
  uniqueConstraints = Array(new UniqueConstraint(name = "uq_role_tenant_name", columnNames = Array("tenant", "name")))
)
@Cacheable
@Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
class Role extends AbstractEntity {

  @Size(min = 3, max = 80)
  @NotBlank
  @Column(nullable = false, length = 80)
  @SchemaId("6619bfcf")
  @JsonbProperty
  var name: String = uninitialized

  @Size(min = 3, max = 80)
  @NotBlank
  @Column(nullable = false, length = 80)
  @SchemaId("678d4caa")
  @JsonbProperty
  var description: String = uninitialized

}

object Role extends RepositoryContext[Role]
