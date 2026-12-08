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
@SchemaId("d3705a8b")
@DiscriminatorValue("boolean")
@Localized(defaultLocale = "de", fallbackLocale = "en")
@JsonbSubtype(alias = "GalleryBooleanField", `type` = classOf[GalleryBooleanField])
class GalleryBooleanField extends GalleryField {
  @JsonbProperty("label")
  @Translation(column = "label")
  @SchemaId("849cd1f0")
  @NotBlank
  @Size(max = 120)
  var booleanLabel: String = null
  override def label: String = booleanLabel
  override def label_=(value: String): Unit = booleanLabel = value
  @JsonbProperty
  @Column(name = "boolean_value")
  @SchemaId("931be7dc")
  var value: Boolean = false

}
object GalleryBooleanField extends SchemaProvider[GalleryBooleanField.Schema] {
  class Schema extends AbstractEntitySchema[GalleryBooleanField](RuntimeContext.entityManager()) {
    val key = reference(_.key, classOf[AdministratorRule[GalleryBooleanField]])
    val booleanLabel = property(_.booleanLabel, classOf[AdministratorRule[GalleryBooleanField]])
    val position = reference(_.position, classOf[AdministratorRule[GalleryBooleanField]])
    val value = reference(_.value, classOf[AdministratorRule[GalleryBooleanField]])
  }
}
