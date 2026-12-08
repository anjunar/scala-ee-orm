package com.anjunar.scalaee.orm.pilot.gallery

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

@SchemaId("d3705a8b") @Discriminator("boolean")
final class GalleryBooleanField extends GalleryField:
  @SchemaId("931be7dc") @Column("boolean_value") val value = Property(false)
