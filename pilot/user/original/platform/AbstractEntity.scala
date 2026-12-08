package com.anjunar.stack.platform.entity

import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import jakarta.persistence.{Column, MappedSuperclass}
import org.hibernate.annotations.TenantId

import scala.compiletime.uninitialized

@MappedSuperclass
abstract class AbstractEntity extends AbstractGlobalEntity {

  /** Owning tenant; Hibernate fills it on persist and restricts every query to the current tenant. */
  @TenantId
  @SchemaId("02831638")
  @Column(nullable = false, updatable = false, length = 40)
  var tenant: String = uninitialized

}
