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
import java.math.{BigDecimal as JavaBigDecimal}

@Entity
@SchemaId("eb35c96a")
@DiscriminatorValue("number")
@Localized(defaultLocale = "de", fallbackLocale = "en")
@JsonbSubtype(alias = "GalleryNumberField", `type` = classOf[GalleryNumberField])
class GalleryNumberField extends GalleryField {
  @JsonbProperty("label")
  @Translation(column = "label")
  @SchemaId("3c291d48")
  @NotBlank
  @Size(max = 120)
  var numberLabel: String = null
  override def label: String = numberLabel
  override def label_=(value: String): Unit = numberLabel = value
  @JsonbProperty
  @Digits(integer = 12, fraction = 6)
  @UseConverter(classOf[GalleryDecimalConverter])
  @Column(name = "number_value", precision = 18, scale = 6)
  @SchemaId("3ea7b40d")
  var value: JavaBigDecimal = null
  @JsonbProperty
  @Translation
  @SchemaId("f47e0b92")
  @Size(max = 24)
  var unit: String = null
}
object GalleryNumberField extends SchemaProvider[GalleryNumberField.Schema] {
  class Schema extends AbstractEntitySchema[GalleryNumberField](RuntimeContext.entityManager()) {
    val key = reference(_.key, classOf[AdministratorRule[GalleryNumberField]])
    val numberLabel = property(_.numberLabel, classOf[AdministratorRule[GalleryNumberField]])
    val position = reference(_.position, classOf[AdministratorRule[GalleryNumberField]])
    val value = reference(_.value, classOf[AdministratorRule[GalleryNumberField]])
    val unit = property(_.unit, classOf[AdministratorRule[GalleryNumberField]])
  }
}
