package com.anjunar.scalaee.orm.pilot.gallery

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

@SchemaId("51c7b4e0") @Discriminator("text")
final class GalleryTextField extends GalleryField:
  @SchemaId("c6b1e723") @Localized val value = Property(Option.empty[String])
