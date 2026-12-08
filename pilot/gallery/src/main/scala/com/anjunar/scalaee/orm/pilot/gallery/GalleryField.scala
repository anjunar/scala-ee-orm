package com.anjunar.scalaee.orm.pilot.gallery

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

/** Typed project-specific metadata. Labels and values travel with the picture, independently of its tenant UI.
  *
  * One table for every kind of field, told apart by `field_type` (3.5). Owned by the picture: its rows go with it,
  * `gallery_image_id` and `position` are the ORM's (the list's order), so the application's `owner` and `position`
  * members are gone. The label is one localized member of the base: the I18n runtime's limit that made each subclass
  * declare its own does not exist here.
  */
@Table("Gallery#Field") @SchemaId("c9582fa1") @Discriminator(column = "field_type")
abstract class GalleryField extends Entity:
  @SchemaId("769fed40") @Column("field_key") val key = Property("")
  @SchemaId("6ba51ec7") @Localized val label        = Property("")
