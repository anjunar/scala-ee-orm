package com.anjunar.scalaee.orm.poc

import java.time.Instant

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property, SetProperty}

// WP3 (docs/wp3/report.md, P1-F4, phase 5's limits): `@Generated` below the root and on variants, owned collections
// declared on a variant.

@Table("w3_pad")
final class W3Pad extends Root:
  val name  = Property("")
  val notes = SetProperty[W3Note]()

@Table("w3_note")
final class W3Note extends Entity:
  val label = Property("")
  @Generated val created = Property(Instant.EPOCH)

/** A hierarchy whose variants differ in what they own, as the stack's structured page sections. */
@Table("w3_section") @Discriminator(column = "kind")
abstract class W3Section extends Root:
  val title = Property("")

@Discriminator("faq")
final class W3Faq extends W3Section:
  @Generated val stamped = Property(Instant.EPOCH)
  val items = ListProperty[W3Item]()

@Discriminator("text")
final class W3Text extends W3Section:
  val body = Property("")
  val tags = SetProperty[W3Tag]()

@Table("w3_item")
final class W3Item extends Entity:
  val q = Property("")
  @Generated val created = Property(Instant.EPOCH)

@Table("w3_tag")
final class W3Tag extends Entity:
  val name = Property("")