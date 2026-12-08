package com.anjunar.stack.gallery

import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import com.anjunar.hibernatei18n.annotation.{Localized, Translation}
import com.anjunar.json.mapper.schema.SchemaProvider
import com.anjunar.json.mapper.annotations.UseConverter
import com.anjunar.json.mapper.converter.JacksonJsonConverter
import com.anjunar.scala.universe.ResolvedClass
import com.anjunar.stack.platform.RuntimeContext
import com.anjunar.stack.platform.entity.{AbstractEntity, AbstractEntitySchema}
import com.anjunar.stack.user.AdministratorRule
import jakarta.json.bind.annotation.{JsonbProperty, JsonbSubtype}
import jakarta.persistence.*
import jakarta.validation.constraints.{Digits, NotBlank, Pattern, Size}

/** Typed project-specific metadata. Labels and values travel with the picture, independently of its tenant UI. */
@Entity
@SchemaId("c9582fa1")
@Table(name = "Gallery#Field")
@Inheritance(strategy = InheritanceType.SINGLE_TABLE)
@DiscriminatorColumn(name = "field_type", length = 24)
abstract class GalleryField extends AbstractEntity {
  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(name = "gallery_image_id", nullable = false)
  @SchemaId("87be9ca4")
  var owner: GalleryImage = null

  @JsonbProperty
  @NotBlank
  @Size(max = 80)
  @Pattern(regexp = "^[a-z0-9]+(-[a-z0-9]+)*$")
  @Column(name = "field_key", nullable = false, length = 80)
  @SchemaId("769fed40")
  var key: String = ""

  // Each concrete localized owner declares its translated label. The I18n runtime
  // cannot share an inherited translated member between multiple localized owners.
  def label: String
  def label_=(value: String): Unit

  @JsonbProperty
  @Column(nullable = false)
  @SchemaId("872ac9d1")
  var position: Int = 0
}

object GalleryField extends SchemaProvider[GalleryField.Schema] {
  class Schema extends AbstractEntitySchema[GalleryField](RuntimeContext.entityManager()) {
    val key = reference(_.key, classOf[AdministratorRule[GalleryField]])
    val label = property(_.label, classOf[AdministratorRule[GalleryField]])
    val position = reference(_.position, classOf[AdministratorRule[GalleryField]])
  }
}
