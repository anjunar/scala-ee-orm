package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property}

// WP12b (docs/wp12b/report.md): deferred values, large columns read on access, as the stack's Core#Media.data.

/** A medium: its bytes and its preview deferred, a long text deferred, an owned part with deferred bytes. */
@Table("wp12b_media")
final class W12bMedia extends Root:
  val name    = Property("")
  val data    = Property(Deferred.of(Array.emptyByteArray))
  val preview = Property(Option.empty[Deferred[Array[Byte]]])
  val text    = Property(Deferred.of(""))
  val parts   = ListProperty[W12bPart]()

@Table("wp12b_part")
final class W12bPart extends Entity:
  val label = Property("")
  val blob  = Property(Deferred.of(Array.emptyByteArray))

/** Refused: a localized deferred text. */
final class BadW12bLocalized extends Root:
  @Localized val text = Property(Deferred.of(""))

/** Refused: deferred values in an array column. */
final class BadW12bArray extends Root:
  val texts = ListProperty[Deferred[String]]()