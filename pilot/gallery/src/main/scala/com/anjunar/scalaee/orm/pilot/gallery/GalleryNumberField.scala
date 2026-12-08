package com.anjunar.scalaee.orm.pilot.gallery

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

@SchemaId("eb35c96a") @Discriminator("number")
final class GalleryNumberField extends GalleryField:
  @SchemaId("3ea7b40d") @Column("number_value") val value = Property(Option.empty[BigDecimal])
  @SchemaId("f47e0b92") @Localized val unit                = Property(Option.empty[String])
