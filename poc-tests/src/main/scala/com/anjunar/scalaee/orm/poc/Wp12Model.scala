package com.anjunar.scalaee.orm.poc

import java.time.{LocalDateTime, LocalTime}

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property}

// WP12 (docs/wp12/report.md): codecs, the converter SPI, JSON columns and the members the ORM leaves alone.

/** A secret kept in another form, as the stack's `CalendarSecretConverter` keeps it encrypted. */
object W12Secret extends ColumnConverter[String, String]:
  def toColumn(value: String): String   = "enc:" + value.reverse
  def fromColumn(stored: String): String = stored.stripPrefix("enc:").reverse

/** A typed value in a JSON column. */
final case class W12Point(x: Int, y: Int)

object W12PointJson extends ColumnConverter[W12Point, Json]:
  def toColumn(p: W12Point): Json = new Json.Obj(Vector("x" -> Json.Num(p.x), "y" -> Json.Num(p.y)))
  def fromColumn(j: Json): W12Point = j match
    case o: Json.Obj =>
      def n(k: String) = o.fields.collectFirst { case (`k`, v: Json.Num) => v.lexeme.toInt }.getOrElse(0)
      W12Point(n("x"), n("y"))
    case other => throw new IllegalStateException(s"not a point: $other")

/** A document kept as text, as the stack's `LexicalDocumentConverter` keeps one per locale. */
final case class W12Note(text: String)

object W12NoteText extends ColumnConverter[W12Note, String]:
  def toColumn(n: W12Note): String   = "note:" + n.text
  def fromColumn(s: String): W12Note = W12Note(s.stripPrefix("note:"))

@Table("wp12_sample")
final class W12Sample extends Root:
  val name     = Property("")
  val at       = Property(LocalDateTime.of(2000, 1, 1, 0, 0))
  val atOpt    = Property(Option.empty[LocalDateTime])
  val time     = Property(LocalTime.MIDNIGHT)
  val amount   = Property(java.math.BigDecimal.ZERO)
  val bytes    = Property(Array.emptyByteArray)
  val blob     = Property(Option.empty[Array[Byte]])
  val doc      = Property[Json](new Json.Obj(Vector.empty))
  @JsonColumn val raw = Property("{}")
  @Convert(W12Secret) val secret        = Property("")
  @Convert(W12Secret) val secretOpt     = Property(Option.empty[String])
  @Convert(W12PointJson) val point      = Property(W12Point(0, 0))
  @Localized @Convert(W12NoteText) val note = Property(W12Note(""))
  @Generated val stamped = Property(LocalDateTime.of(2000, 1, 1, 0, 0))
  val times    = ListProperty[LocalDateTime]()
  /** Left alone: a JPA `@Transient` field, a derived `def` (F-UP17). */
  @Transient var cache: String = ""
  @Transient val scratch       = Property("")
  def label: String = s"${name.get} at ${at.get}"

/** Refused: a converter of another type. */
final class BadW12Convert extends Root:
  @Convert(W12Secret) val count = Property(0)

/** Refused: `@JsonColumn` on a number. */
final class BadW12Json extends Root:
  @JsonColumn val count = Property(0)