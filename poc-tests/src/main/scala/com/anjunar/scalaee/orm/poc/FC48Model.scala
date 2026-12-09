package com.anjunar.scalaee.orm.poc

import java.math.BigDecimal

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property
import com.anjunar.scalaee.validation.constraints.{Min, NotNull, Null}

// F-C4-8 (the stack's port, 1.1): `@NotNull` on a reference refuses an empty `Ref`, as Hibernate refused a null
// association. The stack's three cases: a product's shop (Default), a gallery item's image and a video's poster
// (Publication).

/** The stack's publication group. */
trait FcPublication

@Table("fc_shop")
final class FcShop extends Root:
  val name = Property("")

@Table("fc_media")
final class FcMedia extends Root:
  val name = Property("")

@Table("fc_product")
final class FcProduct extends Root:
  @NotNull val shop                 = Property(Ref.empty[FcShop])
  @Min(0) val priceAmount           = Property(BigDecimal.ZERO)
  @Null val replacedBy              = Property(Ref.empty[FcProduct])

@Table("fc_gallery_item")
final class FcGalleryItem extends Root:
  @NotNull(groups = Array(classOf[FcPublication])) val image = Property(Ref.empty[FcMedia])

@Table("fc_youtube_item")
final class FcYouTubeItem extends Root:
  @NotNull(groups = Array(classOf[FcPublication])) val poster = Property(Ref.empty[FcMedia])