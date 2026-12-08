package com.anjunar.stack.platform.entity

import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import com.anjunar.json.mapper.provider.{DTO, EntityProvider}
import com.anjunar.stack.platform.rest.types.LinksContainer
import com.anjunar.stack.platform.validation.ValidatedEntity
import jakarta.json.bind.annotation.JsonbProperty
import jakarta.persistence.{Id, MappedSuperclass, PrePersist, PreUpdate, Version}

import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util
import scala.compiletime.uninitialized

/**
 * An entity shared by all tenants, such as the system settings. Only [[AbstractEntity]] adds the tenant; everything
 * else about identity, versioning and timestamps is the same for both.
 */
@MappedSuperclass
abstract class AbstractGlobalEntity extends EntityProvider with DTO with LinksContainer with ValidatedEntity {

  @Id
  @SchemaId("0060340f")
  @JsonbProperty
  override val id: util.UUID = util.UUID.randomUUID()

  @Version
  @SchemaId("00917c88")
  @JsonbProperty
  var version: Long = -1L

  @SchemaId("01795adf")
  @JsonbProperty
  var created: LocalDateTime = uninitialized

  @SchemaId("01a86e8f")
  @JsonbProperty
  var modified: LocalDateTime = uninitialized

  // Database precision: the managed value equals the stored one, so a response needs no refresh after saving.
  @PreUpdate
  def preUpdate(): Unit = {
    modified = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS)
  }

  @PrePersist
  def prePersist(): Unit = {
    created = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS)
    modified = created
  }

  def isNew(): Boolean = version == -1L

}
