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

@Entity
@SchemaId("51c7b4e0")
@DiscriminatorValue("text")
@Localized(defaultLocale = "de", fallbackLocale = "en")
@JsonbSubtype(alias = "GalleryTextField", `type` = classOf[GalleryTextField])
class GalleryTextField extends GalleryField {
  // Distinct Hibernate member names avoid formula collisions between single-table subclasses.
  // The shared REST contract and translation column remain "label".
  @JsonbProperty("label")
  @Translation(column = "label")
  @SchemaId("6ba51ec7")
  @NotBlank
  @Size(max = 120)
  var textLabel: String = null
  override def label: String = textLabel
  override def label_=(value: String): Unit = textLabel = value
  @JsonbProperty
  @Translation
  @SchemaId("c6b1e723")
  @Size(max = 4000)
  var value: String = null
}
object GalleryTextField extends SchemaProvider[GalleryTextField.Schema] {
  class Schema extends AbstractEntitySchema[GalleryTextField](RuntimeContext.entityManager()) {
    val key = reference(_.key, classOf[AdministratorRule[GalleryTextField]])
    val textLabel = property(_.textLabel, classOf[AdministratorRule[GalleryTextField]])
    val position = reference(_.position, classOf[AdministratorRule[GalleryTextField]])
    val value = property(_.value, classOf[AdministratorRule[GalleryTextField]])
  }
}
