package com.anjunar.scalaee.orm

import scala.collection.mutable

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.core.{Codec, ColumnMapping, EntityMapping}
import com.anjunar.scalaee.property.Property
import com.anjunar.scalaee.property.path.{PathStep, PropertyPath}
import com.anjunar.scalaee.reflection.TypeToken

/** The exact-locale editor of one entity's localized members (WP2, after `hibernate-i18n`'s editor): every language of
  * a member, not only the session's. `session.translations(entity)` answers it, one per entity and session.
  *
  * A value is read and written in exactly the locale named, without fallback. The session's own locale goes through the
  * member itself, so what is loaded stays as the application sees it; any other locale is kept here until the next
  * save of the entity's aggregate, which writes the member's every language in the same statement, under the
  * aggregate's version (D-I1, D-I2). Values are of the member's type (for an `Option` member its element). The stored
  * languages are read with one statement the first time they are asked for; a new entity has none.
  *
  * A member is named by a selector of the entity's class, `translations.get(_.title, "en")`, typed by the member (WP23);
  * by its name, `get("title", "en")`, where the name comes from outside the program.
  */
final class Translations[E <: Entity] private[orm] (session: Session, val entity: E, mapping: EntityMapping, loaded0: Boolean):
  private val columns: Vector[ColumnMapping] = mapping.columns.filter(_.localized)
  private var stored: Map[String, Map[String, Json]] | Null = if loaded0 then null else Map.empty
  private val edits = mutable.LinkedHashMap.empty[String, mutable.LinkedHashMap[String, Option[Json]]]

  /** The session's own locale: read and written through the member. */
  def activeLocale: String = session.activeLocale

  /** The entity's localized members, by name. */
  def members: Vector[String] = columns.map(_.name)

  /** Every locale any localized member has a value in, the edits and the session's own included, sorted. */
  def locales: Vector[String] = members.flatMap(m => values(m).keys).distinct.sorted

  /** The value of `member` in exactly `locale`, `None` where it has none there. */
  def get(member: String, locale: String): Option[Any] =
    val c = column(member)
    if locale == activeLocale && session.memberChanged(c, entity) then
      c.value(entity) match
        case o: Option[?] => o
        case v            => Option(v)
    else written(c).asInstanceOf[Json.Obj].fields.collectFirst { case (`locale`, j) => base(c).decode(j, null) }

  /** As `get`, the member named by a selector (WP23): `get(_.title, "en")` is an `Option[String]` for a member
    * `Property[Option[String]]` or `Property[String]`.
    */
  inline def get[V](inline select: E => Property[V], locale: String)(using token: TypeToken[E]): Option[Translations.Value[V]] =
    get(Translations.nameOf(PropertyPath[E](select)), locale).asInstanceOf[Option[Translations.Value[V]]]

  /** As `set`, the member named by a selector (WP23); the value is of the member's type, for an `Option` its element. */
  inline def set[V](inline select: E => Property[V], locale: String, value: Translations.Value[V])(using token: TypeToken[E]): Unit =
    set(Translations.nameOf(PropertyPath[E](select)), locale, value)

  /** As `remove`, the member named by a selector (WP23). */
  inline def remove[V](inline select: E => Property[V], locale: String)(using token: TypeToken[E]): Unit =
    remove(Translations.nameOf(PropertyPath[E](select)), locale)

  /** As `texts`, the member named by a selector (WP23). */
  inline def texts[V](inline select: E => Property[V])(using token: TypeToken[E]): Map[String, String] =
    texts(Translations.nameOf(PropertyPath[E](select)))

  /** Every value of `member`, by locale, as text. */
  def texts(member: String): Map[String, String] =
    values(member).collect { case (l, Json.Str(s)) => l -> s }

  /** Sets `member` in `locale` to `value`; in the session's own locale through the member. A value equal to the
    * fallback the member was loaded with is stored too: the language has it from the next save on.
    */
  def set(member: String, locale: String, value: Any): Unit =
    val c = column(member)
    if value == null then throw new IllegalArgumentException(s"$member in $locale: no value; remove it instead")
    val inner = value match
      case o: Option[?] => o.getOrElse(throw new IllegalArgumentException(s"$member in $locale: None; remove it instead"))
      case v            => v
    if locale == activeLocale then
      c.write(entity, if c.codec.isInstanceOf[Codec.Optional] then Some(inner) else inner)
      keepOwn(c, base(c).encode(inner))
    else edit(c, locale, Some(base(c).encode(inner)))

  /** Removes `member`'s value in `locale`. In the session's own locale an optional member becomes `None`; a member that
    * is not optional always has a value there, and refuses.
    */
  def remove(member: String, locale: String): Unit =
    val c = column(member)
    if locale == activeLocale then
      if c.codec.isInstanceOf[Codec.Optional] then
        c.write(entity, None)
        edits.get(c.name).foreach(_.remove(locale))
      else throw new IllegalArgumentException(s"$member is not optional: in the session's locale $locale it is set, not removed")
    else edit(c, locale, None)

  /** Copies every value of `from` in a locale other than the session's into this entity, member by member (a draft of
    * an entity of the same class takes its other languages, as `hibernate-i18n`'s `copyInactive`). Values this entity
    * has in locales `from` has none in stay.
    */
  def copyInactive(from: Translations[?]): Unit =
    for c <- columns do
      val source = from.values(c.name)
      for (l, j) <- source if l != activeLocale do edit(c, l, Some(j))

  // ---- for the save ---------------------------------------------------------------------------------------------------

  /** Whether `c` has edits the next save writes. */
  private[orm] def dirty(c: ColumnMapping): Boolean = edits.get(c.name).exists(_.nonEmpty)

  /** Every language of `c` as the save writes it: the stored ones with the edits; the session's own from the member
    * where the member changed since it was loaded (otherwise the member may hold a fallback, which is not that locale's).
    */
  private[orm] def written(c: ColumnMapping): Json =
    if !session.memberChanged(c, entity) then return new Json.Obj(current(c).toVector.sortBy(_._1))
    val active = c.read(entity)
    val all    = current(c) - activeLocale
    new Json.Obj((if active == Json.Null then all else all + (activeLocale -> active)).toVector.sortBy(_._1))

  /** The save wrote the entity: what it wrote is what is stored, after any save of the aggregate, also one that changed
    * only the members (F-C4-9: an entity new in the session, saved in its language, had no stored language here).
    * Called before the snapshots move, so `written` still sees which members changed. Where the stored languages were
    * never read, they are read again on the next question, from the row the save wrote.
    */
  private[orm] def saved(): Unit =
    stored = if stored == null then null else values0()
    edits.clear()

  // ---- inside ---------------------------------------------------------------------------------------------------------

  private def column(member: String): ColumnMapping =
    columns.find(_.name == member).getOrElse(throw new IllegalArgumentException(
      s"${mapping.descriptor.name}.$member is not a localized member; those are ${members.mkString(", ")}"))

  private def base(c: ColumnMapping): Codec = c.codec match
    case o: Codec.Optional => o.inner
    case other             => other

  private def edit(c: ColumnMapping, locale: String, value: Option[Json]): Unit =
    if locale.isEmpty then throw new IllegalArgumentException("a locale is not empty")
    session.checkWritable("translations")
    edits.getOrElseUpdate(c.name, mutable.LinkedHashMap.empty)(locale) = value

  /** Keeps a value set in the session's own locale as an edit where the member alone would not say that it was set: it
    * equals the fallback the member was loaded with, and the locale has none of its own.
    */
  private def keepOwn(c: ColumnMapping, value: Json): Unit =
    edits.get(c.name).foreach(_.remove(activeLocale))
    if !session.readOnly && !session.memberChanged(c, entity) && !storedOf(c).get(activeLocale).contains(value) then
      edit(c, activeLocale, Some(value))

  private def storedOf(c: ColumnMapping): Map[String, Json] =
    if stored == null then stored = session.storedTranslations(mapping, entity, columns)
    stored.nn.getOrElse(c.name, Map.empty)

  /** The stored languages of `c` with the edits applied, the session's own as stored. */
  private def current(c: ColumnMapping): Map[String, Json] =
    edits.get(c.name).fold(storedOf(c))(_.foldLeft(storedOf(c)) {
      case (m, (l, Some(j))) => m + (l -> j)
      case (m, (l, None))    => m - l
    })

  private def values0(): Map[String, Map[String, Json]] =
    columns.map(c => c.name -> written(c).asInstanceOf[Json.Obj].fields.toMap).toMap

  /** Every value of `member` by locale, the session's own from the member. */
  private def values(member: String): Map[String, Json] =
    val c = column(member)
    written(c).asInstanceOf[Json.Obj].fields.toMap

object Translations:
  /** The type of a localized member's values: the member's, for an `Option` its element. */
  type Value[V] = V match
    case Option[a] => a
    case _         => V

  /** The name of the member a selector names; a localized member is one of the entity itself. */
  def nameOf(path: PropertyPath[?, ?]): String = path.steps match
    case Seq(PathStep.Member(name)) => name
    case _ => throw new IllegalArgumentException(s"$path: the translations name a member of the entity itself")
