package com.anjunar.scalaee.orm.core

import java.util.UUID

import scala.collection.mutable

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.resolution.{LogicalProperty, PropertyModel, PropertyResolver}
import com.anjunar.scalaee.reflection.{ClassDescriptor, ClassKind, EnumDescriptor, Reflection, SymbolId, Type}

/** The relational mapping of entity classes (docs/ARCHITECTURE.md 3), derived from their types through Reflection and
  * Property's resolution engine; annotations only deviate (3.6). Phase 1: scalar columns, `Option` for
  * nullable ones, Scala 3 enums as text, references, value arrays and `jsonb` maps (3.4), owned entities in lists, sets
  * and `Property[Option[E]]` at any fixed depth (3.1). `@Embedded` classes as prefixed columns. Inheritance is not built yet.
  */
final class Mapping(val resolver: PropertyResolver):
  private val byClass = mutable.HashMap.empty[String, EntityMapping]
  private lazy val valueRoots: Map[SymbolId, TableSource] =
    TableSource.discovered.groupBy(_.model.id).map { (id, definitions) =>
      if definitions.size != 1 then throw new MappingException(s"${id.value}: multiple table definitions")
      id -> definitions.head
    }
  private val valueOwned = mutable.HashMap.empty[SymbolId, String]

  private[core] def definition(d: ClassDescriptor[?]): Option[TableSource] = valueRoots.get(d.id)
  private[core] def ownedTable(d: ClassDescriptor[?]): Option[String] = valueOwned.get(d.id)

  private[core] def registerOwned(d: ClassDescriptor[?], table: String): Unit =
    if isRoot(d) then throw new MappingException(s"${d.fullName}: a root cannot be owned; use Ref")
    valueOwned.get(d.id) match
      case Some(existing) if existing != table => throw new MappingException(s"${d.fullName} is owned by both $existing and $table")
      case _ => valueOwned(d.id) = table

  def of(d: ClassDescriptor[?]): EntityMapping =
    byClass.get(d.id.value) match
      case Some(m) => m
      case None =>
        val m = new EntityMapping(this, d.asInstanceOf[ClassDescriptor[Any]])
        byClass(d.id.value) = m
        try
          m.complete()
          m
        catch
          case e: Exception =>
            byClass.remove(d.id.value)
            throw e

  /** The tables of the aggregates with a space (8.1.1), which `Database.spaceTables` finds before its first session;
    * `null` before that.
    */
  @volatile private[orm] var spaceTables: Set[String] | Null = null

  /** The mappings derived so far. */
  private[orm] def known: Vector[EntityMapping] = byClass.values.toVector

  def of(symbol: SymbolId): EntityMapping =
    of(Reflection.registry.bySymbol(symbol).getOrElse(throw new MappingException(s"${symbol.value} is not described by Reflection")))

  private val rootDescriptor   = Reflection.of[Root]
  private val entityDescriptor = Reflection.of[Entity]

  private[core] def hierarchyOf(d: ClassDescriptor[?]): Option[ClassDescriptor[Any]] =
    Mapping.hierarchyOf(d).orElse {
      Mapping.ancestry(d).find { c =>
        (c.modifiers.isAbstract || c.kind == ClassKind.Trait) && definition(c).exists(_.discriminatorColumn.isDefined)
      }.map(_.asInstanceOf[ClassDescriptor[Any]])
    }

  def isRoot(d: ClassDescriptor[?]): Boolean =
    d.isSubclassOf(rootDescriptor) || definition(d).isDefined || hierarchyOf(d).exists(h => definition(h).isDefined)
  def isEntity(d: ClassDescriptor[?]): Boolean =
    d.isSubclassOf(entityDescriptor) || isRoot(d) || ownedTable(d).isDefined

object Mapping:
  /** `OrderLine` → `order_line` (3.6). */
  def snake(name: String): String =
    val b = new StringBuilder
    for (c, i) <- name.zipWithIndex do
      if c.isUpper then
        if i > 0 then b.append('_')
        b.append(c.toLower)
      else b.append(c)
    b.toString

  def quote(identifier: String): String = "\"" + identifier.replace("\"", "\"\"") + "\""

  /** The package of the ORM's own annotations (`@Column`, `@Table`, ...), as Reflection spells a symbol. */
  private val ownAnnotations = "com/anjunar/scalaee/orm/"

  /** The text of the model error ORM009 (F-C4-2): an annotation present without an instance. */
  val noInstanceHint: String =
    "Reflection older than 1.1 cannot instantiate secondary annotation constructors; move the reflection version (build or sbt plugin) to 1.1"

  /** `@OrderBy`'s text (1.1, WP19): `member [asc|desc], …` over `target`'s columns (an embedded member's by its dotted
    * name). A localized or array column has no order of its own.
    */
  def orderOf(spec: String, target: EntityMapping, where: String): Vector[(ColumnMapping, Boolean)] =
    val parts = spec.split(",").toVector.map(_.trim).filter(_.nonEmpty)
    if parts.isEmpty then throw new MappingException(s"$where: @OrderBy names at least one member")
    parts.map { part =>
      val words = part.split("\\s+").toVector
      val asc = words.drop(1) match
        case Vector()                                   => true
        case Vector(w) if w.equalsIgnoreCase("asc")     => true
        case Vector(w) if w.equalsIgnoreCase("desc")    => false
        case _ => throw new MappingException(s"$where: @OrderBy(\"$spec\"): \"$part\" is not `member`, `member asc` or `member desc`")
      val col = target.columns.find(_.name == words.head).orElse(Option.when(words.head == "id")(target.id)).getOrElse(
        throw new MappingException(s"$where: @OrderBy(\"$spec\"): ${target.descriptor.name} has no column member ${words.head}"))
      if col.localized || col.codec.isInstanceOf[Codec.ArrayOf] then
        throw new MappingException(s"$where: @OrderBy(\"$spec\"): ${words.head} is localized or an array; order by a plain column")
      (col, asc)
    }

  /** Refuses an annotation of the ORM's own (a class directly in `com.anjunar.scalaee.orm`) that Reflection describes
    * without an instance (1.1, F-C4-2, ORM009). Reflection 1.0 gives none for an annotation written through a secondary
    * constructor, `@Column("x")` since WP13, and only warns (R102); read past, the column would silently fall back to
    * its derived name. The ORM never ignores one of its own annotations.
    */
  def requireInstances(annotations: Iterable[com.anjunar.scalaee.reflection.Annotation], where: => String): Unit =
    val it = annotations.iterator
    while it.hasNext do
      val a = it.next()
      val t = a.annotationType.value
      if t.startsWith(ownAnnotations) && t.indexOf('/', ownAnnotations.length) < 0 && a.instance.isEmpty then
        val name = t.substring(ownAnnotations.length).stripSuffix("#").stripSuffix(".")
        throw new MappingException(s"$where: @$name has no instance; $noInstanceHint")

  /** The class and the described classes it extends. */
  def ancestry(d: ClassDescriptor[?]): Seq[ClassDescriptor[?]] =
    d +: d.baseTypes.flatMap {
      case Type.Class(s)                  => Reflection.registry.bySymbol(s)
      case Type.Applied(Type.Class(s), _) => Reflection.registry.bySymbol(s)
      case _                              => None
    }.filter(_.id.value != d.id.value)

  /** Whether the class or a class it extends carries `A`. */
  def annotatedUp[A](d: ClassDescriptor[?])(using com.anjunar.scalaee.reflection.TypeToken[A]): Boolean =
    ancestry(d).exists(_.annotation[A].isDefined)

  /** The base of the single-table hierarchy of `d` (3.5): the nearest abstract class in its ancestry, itself included,
    * that carries `@Discriminator`.
    */
  def hierarchyOf(d: ClassDescriptor[?]): Option[ClassDescriptor[Any]] =
    ancestry(d).find(c => (c.modifiers.isAbstract || c.kind == ClassKind.Trait) && c.annotation[Discriminator].isDefined)
      .map(_.asInstanceOf[ClassDescriptor[Any]])

/** How a column's value travels: its SQL type (PostgreSQL's, for `jsonb_to_recordset`, casts and the schema; another dialect maps
  * the codec to its own, Q-O16), its JSON form both ways.
  */
sealed trait Codec:
  def sqlType: String
  def nullable: Boolean = false
  /** The property's value as JSON, for a statement's parameters and for snapshots. */
  def encode(value: Any): Json
  /** The value of a row's JSON. `refs` binds a reference to the session that read it. */
  def decode(json: Json, refs: RefBinder): Any
  /** Whether a member holding `was` and now `now` is unchanged (a snapshot's comparison, 3.3). */
  def unchanged(was: Any, now: Any): Boolean = encode(now) == encode(was)
  /** A value as a change record shows it (4.3, 8.4); a deferred value not read shows as null (WP12b). */
  def recorded(value: Any): Json = encode(value)

trait RefBinder:
  def bind(target: EntityMapping, id: UUID): Ref[?]
  /** A deferred column's value of the row `id` (WP12b): read on access through the session that read the row. */
  def deferred(column: Codec.DeferredColumn, id: UUID): Deferred[?] =
    throw new UnsupportedOperationException(s"a deferred column (${column.column}) needs a session's binder (WP12b)")

object Codec:
  private def str(j: Json, what: String): String = j match
    case Json.Str(s) => s
    case other       => throw new IllegalStateException(s"expected a string for $what, got $other")
  /** An `int4` from the number's text; a form `parseInt` does not take (an exponent, `5.0`) through `BigDecimal`. */
  private def int(n: Json.Num): Int =
    try Integer.parseInt(n.lexeme) catch case _: NumberFormatException => n.toBigDecimal.toIntExact
  private def long(n: Json.Num): Long =
    try java.lang.Long.parseLong(n.lexeme) catch case _: NumberFormatException => n.toBigDecimal.toLongExact
  private def num(j: Json, what: String): Json.Num = j match
    case n: Json.Num => n
    case Json.Str(s) => Json.Num(s)  // bigint and numeric may arrive as text (`::text`)
    case other       => throw new IllegalStateException(s"expected a number for $what, got $other")

  object Text extends Codec:
    def sqlType                    = "text"
    def encode(v: Any): Json       = Json.Str(v.asInstanceOf[String])
    def decode(j: Json, r: RefBinder) = str(j, "text")
  object Int4 extends Codec:
    def sqlType                    = "int4"
    def encode(v: Any): Json       = Json.Num(v.asInstanceOf[Int])
    def decode(j: Json, r: RefBinder) = int(num(j, "int4"))
  object Int8 extends Codec:
    def sqlType                    = "int8"
    def encode(v: Any): Json       = Json.Num(v.asInstanceOf[Long])
    def decode(j: Json, r: RefBinder) = long(num(j, "int8"))
  object Float8 extends Codec:
    def sqlType                    = "float8"
    def encode(v: Any): Json       = Json.Num(v.asInstanceOf[Double])
    def decode(j: Json, r: RefBinder) = num(j, "float8").toDouble
  object Bool extends Codec:
    def sqlType                    = "bool"
    def encode(v: Any): Json       = Json.Bool(v.asInstanceOf[Boolean])
    def decode(j: Json, r: RefBinder) = j match
      case Json.Bool(b) => b
      case n: Json.Num  => n.lexeme != "0" // SQLite keeps a boolean as 0 or 1 (14.4)
      case other        => throw new IllegalStateException(s"expected a boolean, got $other")
  object Numeric extends Codec:
    def sqlType                    = "numeric"
    def encode(v: Any): Json       = Json.Num(v.asInstanceOf[BigDecimal])
    def decode(j: Json, r: RefBinder) = num(j, "numeric").toBigDecimal
  object Uuid extends Codec:
    def sqlType                    = "uuid"
    def encode(v: Any): Json       = Json.Str(v.toString)
    def decode(j: Json, r: RefBinder) = UUID.fromString(str(j, "uuid"))
  object Timestamp extends Codec:
    def sqlType                    = "timestamptz"
    def encode(v: Any): Json       = Json.Str(v.toString)
    def decode(j: Json, r: RefBinder) = Timestamps.parse(str(j, "timestamptz"))
  object LocalDate extends Codec:
    def sqlType                    = "date"
    def encode(v: Any): Json       = Json.Str(v.toString)
    def decode(j: Json, r: RefBinder) = java.time.LocalDate.parse(str(j, "date"))
  /** `timestamp` (1.1, WP12, D-S2): a date and time without a zone, written with nine digits of fraction, so that
    * SQLite's text order is time order; read in PostgreSQL's form or this one.
    */
  object LocalDateTime extends Codec:
    def sqlType                    = "timestamp"
    def encode(v: Any): Json       =
      val d = v.asInstanceOf[java.time.LocalDateTime]
      Json.Str(s"${d.toLocalDate}T${Codec.time(d.toLocalTime)}")
    def decode(j: Json, r: RefBinder) = java.time.LocalDateTime.parse(str(j, "timestamp").replace(' ', 'T'))
  /** `time` (1.1, WP12): a time of day without a zone, nine digits of fraction. */
  object LocalTime extends Codec:
    def sqlType                    = "time"
    def encode(v: Any): Json       = Json.Str(Codec.time(v.asInstanceOf[java.time.LocalTime]))
    def decode(j: Json, r: RefBinder) = java.time.LocalTime.parse(str(j, "time"))
  /** `bytea` (1.1, WP12, F-UP4): `Array[Byte]` in its hex form (`\x…`), on SQLite the same text. A byte array is a
    * value: a session sees a new array set on the member, not a change inside one.
    */
  object Bytea extends Codec:
    def sqlType                    = "bytea"
    def encode(v: Any): Json       = Json.Str(Bytes.hex(v.asInstanceOf[Array[Byte]]))
    def decode(j: Json, r: RefBinder) = Bytes.parse(str(j, "bytea"))
  /** `jsonb` (1.1, WP12): a member of type `Json`, the document itself. */
  object JsonValue extends Codec:
    def sqlType                    = "jsonb"
    def encode(v: Any): Json       = v.asInstanceOf[Json]
    def decode(j: Json, r: RefBinder) = j
  /** `jsonb` (1.1, WP12): a text member marked `@JsonColumn`, the document's text; it must parse. */
  object JsonText extends Codec:
    def sqlType                    = "jsonb"
    def encode(v: Any): Json       = Json.parse(v.asInstanceOf[String])
    def decode(j: Json, r: RefBinder) = j.render

  /** A type kept as another codec's (1.1, WP12): `java.math.BigDecimal` as `numeric`, and an application's
    * [[com.anjunar.scalaee.orm.ColumnConverter]]. `to` gives the base codec's value, `from` takes it.
    */
  final class Converted(val base: Codec, val label: String, to: Any => Any, from: Any => Any) extends Codec:
    def sqlType                    = base.sqlType
    def encode(v: Any): Json       = base.encode(to(v))
    def decode(j: Json, r: RefBinder) = from(base.decode(j, r))
    override def toString          = s"Converted($label as ${base.sqlType})"

  val JavaBigDecimal: Codec = new Converted(Numeric, "java.math.BigDecimal",
    v => BigDecimal(v.asInstanceOf[java.math.BigDecimal]), v => v.asInstanceOf[BigDecimal].bigDecimal)

  /** A codec stripped of `Option` and of conversions: the column's own kind. */
  def underlying(c: Codec): Codec = c match
    case o: Optional  => underlying(o.inner)
    case v: Converted => underlying(v.base)
    case d: DeferredColumn => underlying(d.inner)
    case other        => other

  private[core] def time(t: java.time.LocalTime): String =
    def two(n: Int) = if n < 10 then "0" + n else n.toString
    val nanos = t.getNano.toString
    s"${two(t.getHour)}:${two(t.getMinute)}:${two(t.getSecond)}.${"0" * (9 - nanos.length)}$nanos"

  /** A Scala 3 enum without parameters: `text`, the case's name (3.4). */
  final class EnumText(e: EnumDescriptor[Any]) extends Codec:
    /** The cases' names in declaration order: the values a check constraint admits (9). */
    val caseNames: Vector[String] = e.cases.filter(_.value.isDefined).map(_.name).toVector
    private val byName = e.cases.flatMap(c => c.value.map(v => c.name -> v)).toMap
    private val names  = e.cases.flatMap(c => c.value.map(v => v -> c.name)).toMap
    def sqlType                    = "text"
    def encode(v: Any): Json       = Json.Str(names.getOrElse(v, throw new IllegalArgumentException(s"$v is not a case of ${e.name}")))
    def decode(j: Json, r: RefBinder) =
      val n = str(j, e.name)
      byName.getOrElse(n, throw new IllegalStateException(s"$n is not a case of ${e.name}"))

  /** `Option[T]`: the same column, nullable. */
  final class Optional(val inner: Codec) extends Codec:
    def sqlType                    = inner.sqlType
    override def nullable          = true
    def encode(v: Any): Json       = v.asInstanceOf[Option[Any]].fold(Json.Null)(inner.encode)
    def decode(j: Json, r: RefBinder) = if j == Json.Null then None else Some(inner.decode(j, r))
    override def unchanged(was: Any, now: Any): Boolean = (was, now) match
      case (Some(a), Some(b)) => inner.unchanged(a, b)
      case (None, None)       => true
      case _                  => false
    override def recorded(v: Any): Json = v.asInstanceOf[Option[Any]].fold(Json.Null)(inner.recorded)

  /** `Deferred[T]` (1.1, WP12b): `T`'s column, which no load and no query selects. A row answers the entity's id in
    * its place (NULL where the column is), and the binder hands out a value that reads the column on first access.
    * Compared by identity: a value set by the application is a change, a stored one never is, read or not.
    */
  final class DeferredColumn(val inner: Codec) extends Codec:
    /** The table and the column it reads from; set by the mapping. */
    private[orm] var holder: EntityMapping | Null = null
    private[orm] var column: String               = ""
    def sqlType                    = inner.sqlType
    def encode(v: Any): Json       = inner.encode(v.asInstanceOf[Deferred[Any]].get)
    def decode(j: Json, r: RefBinder) = r.deferred(this, UUID.fromString(str(j, "a deferred column's row")))
    override def unchanged(was: Any, now: Any): Boolean = was.asInstanceOf[AnyRef] eq now.asInstanceOf[AnyRef]
    override def recorded(v: Any): Json =
      val d = v.asInstanceOf[Deferred[Any]]
      if d.isLoaded then encode(d) else Json.Null
    override def toString = s"Deferred(${inner.sqlType})"

  /** Whether `c` is a deferred column, optional or not. */
  def deferredOf(c: Codec): Option[DeferredColumn] = c match
    case d: DeferredColumn => Some(d)
    case o: Optional       => deferredOf(o.inner)
    case _                 => None
  /** `Ref[T]`: the target's key, `uuid`, NULL for an empty reference (3.2). */
  final class Reference(val target: SymbolId, mapping: Mapping) extends Codec:
    def sqlType                    = "uuid"
    override def nullable          = true
    def encode(v: Any): Json       = v.asInstanceOf[Ref[?]].id.fold(Json.Null)(id => Json.Str(id.toString))
    def decode(j: Json, r: RefBinder) =
      if j == Json.Null then Ref.empty[Root] else r.bind(mapping.of(target), UUID.fromString(str(j, "reference")))

  private val bySymbol: Map[String, Codec] = Map(
    "java/lang/String#"    -> Text,
    "scala/Predef.String#" -> Text,
    "scala/Int#"           -> Int4,
    "scala/Long#"          -> Int8,
    "scala/Double#"        -> Float8,
    "scala/Boolean#"       -> Bool,
    "scala/math/BigDecimal#" -> Numeric,
    "scala/package.BigDecimal#" -> Numeric,
    "java/util/UUID#"      -> Uuid,
    "java/time/Instant#"   -> Timestamp,
    "java/time/LocalDate#" -> LocalDate,
    "java/time/LocalDateTime#" -> LocalDateTime,
    "java/time/LocalTime#" -> LocalTime,
    "java/math/BigDecimal#" -> JavaBigDecimal,
    "com/anjunar/scalaee/json/Json#" -> JsonValue
  )

  /** The codec of a function's declared SQL result type (7.3). */
  def ofSqlType(t: String): Codec = t match
    case "text"        => Text
    case "int4"        => Int4
    case "int8"        => Int8
    case "float8"      => Float8
    case "bool"        => Bool
    case "numeric"     => Numeric
    case "uuid"        => Uuid
    case "timestamptz" => Timestamp
    case "date"        => LocalDate
    case "timestamp"   => LocalDateTime
    case "time"        => LocalTime
    case "bytea"       => Bytea
    case "jsonb"       => JsonValue
    case other         => throw new MappingException(s"no codec for the SQL type $other")

  /** The codec of a value type, or `None` where the type is not a column of AP0. */
  def of(t: Type, mapping: Mapping): Option[Codec] = t match
    case Type.Class(s) =>
      bySymbol.get(s.value).orElse:
        Reflection.registry.bySymbol(s) match
          case Some(e: EnumDescriptor[?]) => Some(new EnumText(e.asInstanceOf[EnumDescriptor[Any]]))
          case _                          => None
    case Type.Applied(Type.Class(s), Seq(Type.Class(b))) if s.value == "scala/Array#" && b.value == "scala/Byte#" => Some(Bytea)
    case Type.Applied(Type.Class(s), Seq(arg)) if s.value == "scala/Option#" =>
      of(arg, mapping).filterNot(_.nullable).map(new Optional(_))
    case Type.Applied(Type.Class(s), Seq(Type.Class(target))) if s.value == "com/anjunar/scalaee/orm/Ref#" =>
      Some(new Reference(target, mapping))
    case Type.Applied(Type.Class(s), Seq(arg)) if s.value == "com/anjunar/scalaee/orm/Deferred#" =>
      of(arg, mapping).filter(c => !c.nullable && deferredOf(c).isEmpty && !c.isInstanceOf[Reference]).map(new DeferredColumn(_))
    case _ => None

  /** `ListProperty[V]` or `SetProperty[V]` of values: an array column (3.4). A set's elements are sorted by their JSON
    * text, so that a set compares equal whatever its order in memory.
    */
  final class ArrayOf(val element: Codec, sorted: Boolean) extends Codec:
    def sqlType                    = element.sqlType + "[]"
    def encode(v: Any): Json =
      val items = v.asInstanceOf[Iterable[Any]].iterator.map(element.encode).toVector
      Json.Arr(if sorted then items.sortBy(_.render) else items)
    def decode(j: Json, r: RefBinder) = j match
      case Json.Arr(items) => items.map(element.decode(_, r))
      case Json.Null       => Vector.empty
      case other           => throw new IllegalStateException(s"expected an array, got $other")

  /** A localized member's stored values by language (1.1, WP22, G6): `p.translations` decodes its object to a map,
    * each value by the member's codec; none (NULL) is an empty map.
    */
  final class LocalizedMap(val value: Codec) extends Codec:
    def sqlType                    = "jsonb"
    override def nullable          = true
    def encode(v: Any): Json =
      new Json.Obj(v.asInstanceOf[collection.Map[Any, Any]].iterator.map((k, x) => k.asInstanceOf[String] -> value.encode(x)).toVector)
    def decode(j: Json, r: RefBinder) = j match
      case o: Json.Obj => o.fields.iterator.map((k, x) => k -> value.decode(x, r)).toMap
      case Json.Null   => Map.empty[String, Any]
      case other       => throw new IllegalStateException(s"expected an object of languages, got $other")

  /** `MapProperty[String, V]` of values: one `jsonb` object (3.4). */
  final class JsonbMap(val value: Codec) extends Codec:
    def sqlType                    = "jsonb"
    def encode(v: Any): Json =
      new Json.Obj(v.asInstanceOf[collection.Map[Any, Any]].iterator.map((k, x) => k.asInstanceOf[String] -> value.encode(x)).toVector)
    def decode(j: Json, r: RefBinder) = j match
      case o: Json.Obj => o.fields.map((k, x) => k -> value.decode(x, r))
      case Json.Null   => Vector.empty
      case other       => throw new IllegalStateException(s"expected an object, got $other")

/** A column of an entity's table: a scalar property, or a collection of values (an array, a `jsonb` map); `via` leads
  * through `@Embedded` members to the object that holds the property (3.4).
  */
final class ColumnMapping(val property: LogicalProperty[Any], val column: String, val codec: Codec, val generated: Boolean,
                          val via: Vector[LogicalProperty.Plain[Any]] = Vector.empty, val localized: Boolean = false):
  /** A localized column's languages after the session's exact locale (D-I3): `en`, the member's or class's fallback,
    * then the database's locales; set by the mapping. */
  private[orm] var localeChain: Vector[String] = Vector("en")
  /** Whether a localized column has an index per locale (WP2). */
  private[orm] var localeIndexed: Boolean = false
  /** `@Required` (1.1, WP19): `NOT NULL`, and a save refuses it empty. */
  private[orm] var required: Boolean = false
  private[core] var declaredLength: Option[Int] = None
  /** `@References` (1.1, WP19, D-S1): the entity class a plain id names, and whether a delete of it cascades. */
  private[orm] var references: Option[(com.anjunar.scalaee.reflection.SymbolId, Boolean)] = None
  /** Whether the value is empty: an empty `Ref`, `None`, null (1.1, WP19: `@Required`). */
  def isEmpty(owner: Any): Boolean = value(owner) match
    case null       => true
    case None       => true
    case r: com.anjunar.scalaee.orm.Ref[?] => r.isEmpty
    case _          => false
  def name: String        = (via.map(_.name) :+ property.name).mkString(".")
  /** A `Deferred[T]` column (WP12b), optional or not. */
  val deferred: Boolean   = Codec.deferredOf(codec).isDefined
  def quoted: String      = Mapping.quote(column)
  private def holderOf(entity: Any): Any = if via.isEmpty then entity else via.foldLeft(entity)((x, p) => p.get(x))
  def read(owner: Any): Json = codec.encode(value(owner))
  /** The value the column holds, as the codec takes it: a scalar's value, a collection's immutable snapshot. */
  def value(owner: Any): Any =
    val entity = holderOf(owner)
    property match
    case s: LogicalProperty.Scalar[Any] => s.get(entity)
    case l: LogicalProperty.ListOf[Any] => l.instance(entity).snapshot
    case s: LogicalProperty.SetOf[Any]  => s.instance(entity).snapshot
    case m: LogicalProperty.MapOf[Any]  => m.instance(entity).snapshot
    case p: LogicalProperty.Plain[Any]  => p.get(entity)
  def write(owner: Any, value: Any): Unit =
    val entity = holderOf(owner)
    property match
    case s: LogicalProperty.Scalar[Any] => s.writable(entity).get.set(value)
    case l: LogicalProperty.ListOf[Any] => l.writable(entity).get.setAll(value.asInstanceOf[Vector[Any]])
    case s: LogicalProperty.SetOf[Any]  => s.writable(entity).get.setAll(value.asInstanceOf[Vector[Any]])
    case m: LogicalProperty.MapOf[Any]  => m.writable(entity).get.setAll(value.asInstanceOf[Vector[(Any, Any)]])
    case p                              => throw new IllegalStateException(s"${p.name} is not a column")

/** How an owned entity is held (3.1): ordered in a `ListProperty` (a `position` column), unordered in a `SetProperty`,
  * or alone in a `Property[Option[E]]` (an owned to-one entity, at most one row per owner, read with its owner, 4.2).
  */
enum Holding:
  case List, Set, One

/** An owned collection (3.1, 3.6): the elements' table carries the owner's key, and for a list a `position`. The owner
  * is a root or itself an owned entity (rule 4); [[parent]] leads from an owned owner to the collection holding it.
  */
final class CollectionMapping(val owner: EntityMapping, val property: LogicalProperty[Any], val holding: Holding,
                              elementSymbol: SymbolId, val batchSize: Option[Int]):
  def name: String = property.name
  def path: String = s"${owner.descriptor.name}.$name"
  def element: EntityMapping = owner.mapping.of(elementSymbol)
  def ownerColumn: String    = if ownerColumnName != null then ownerColumnName.nn else Mapping.snake(owner.descriptor.name) + "_id"
  /** The owner key's name from `@Column` on the collection (1.1, WP19, F-UP8); null for the derived one. */
  private[orm] var ownerColumnName: String | Null = null
  /** An owned set's load order from `@OrderBy` (1.1, WP19): element columns, ascending or not; then the id. */
  private[orm] var order: Vector[(ColumnMapping, Boolean)] = Vector.empty
  /** Whether a case-class owned collection is held in `Deferred[Vector[E]]` and loaded on first access. */
  private[orm] var deferred: Boolean = false
  def ordered: Boolean       = holding == Holding.List
  /** Read with its owner, never unloaded (4.2): the owned to-one entity. */
  def eager: Boolean         = holding == Holding.One

  /** Whether the holder is loaded (Property 7.9); an owned to-one entity always is. Does not load. */
  def isLoaded(entity: Any): Boolean = property match
    case l: LogicalProperty.ListOf[Any] => l.writable(entity).get.isLoaded
    case s: LogicalProperty.SetOf[Any]  => s.writable(entity).get.isLoaded
    case _                              => true

  /** Makes the holder not loaded, with `loader` (Property 7.9): a loaded one is emptied first, as a refresh does. */
  def unload(entity: Any, loader: () => Unit): Unit = property match
    case l: LogicalProperty.ListOf[Any] =>
      val h = l.writable(entity).get
      if h.isLoaded && !h.isEmpty then h.clear()
      h.unload(loader)
    case s: LogicalProperty.SetOf[Any] =>
      val h = s.writable(entity).get
      if h.isLoaded && !h.isEmpty then h.clear()
      h.unload(loader)
    case p => throw new IllegalStateException(s"${p.name} is read with its owner; it is never unloaded")

  /** Fills a holder that is not loaded (Property 7.9): an ordinary write, delivered if anybody observes it. */
  def fill(entity: Any, xs: Vector[Any]): Unit = property match
    case l: LogicalProperty.ListOf[Any] => l.writable(entity).get.fill(xs)
    case s: LogicalProperty.SetOf[Any]  => s.writable(entity).get.fill(xs)
    case p                              => throw new IllegalStateException(s"${p.name} is not a collection that loads")

  /** Loads the holder now, if it is not loaded (Property 7.9). */
  def load(entity: Any): Unit = property match
    case l: LogicalProperty.ListOf[Any] => l.writable(entity).get.load()
    case s: LogicalProperty.SetOf[Any]  => s.writable(entity).get.load()
    case _                              => ()

  /** The elements in memory, in the holder's order; reading them loads the holder. */
  def elements(entity: Any): Vector[Any] = property match
    case l: LogicalProperty.ListOf[Any] => l.instance(entity).snapshot
    case s: LogicalProperty.SetOf[Any]  => s.instance(entity).snapshot
    case s: LogicalProperty.Scalar[Any] => s.get(entity).asInstanceOf[Option[Any]].toVector
    case p: LogicalProperty.Plain[Any] =>
      p.get(entity) match
        case d: Deferred[?] => d.get.asInstanceOf[Vector[Any]]
        case v              => v.asInstanceOf[Vector[Any]]
    case p                              => throw new IllegalStateException(s"${p.name} is not a collection")

  def setElements(entity: Any, xs: Vector[Any]): Unit = property match
    case l: LogicalProperty.ListOf[Any] => l.writable(entity).get.setAll(xs)
    case s: LogicalProperty.SetOf[Any]  => s.writable(entity).get.setAll(xs)
    case s: LogicalProperty.Scalar[Any] => s.writable(entity).get.set(xs.headOption)
    case p                              => throw new IllegalStateException(s"${p.name} is not a collection")

  /** Registers the holder's containment hook (Property 7.10, XR-O5; 1.1, 14.3): for an owned to-one member the hook
    * gets the `Option`s.
    */
  def containment(entity: Any, hook: com.anjunar.scalaee.property.Containment[Any]): Unit = property match
    case l: LogicalProperty.ListOf[Any] => l.writable(entity).get.containment(hook)
    case s: LogicalProperty.SetOf[Any]  => s.writable(entity).get.containment(hook)
    case s: LogicalProperty.Scalar[Any] => s.writable(entity).get.containment(hook)
    case p                              => throw new IllegalStateException(s"${p.name} is not a collection")


/** A many-to-many member (1.1, WP11, A-O1, 3.2): a `SetProperty[Ref[T]]` of a root or an owned entity, kept in a link
  * table of the owner's aggregate, one row `(owner, target)` per reference, with the tenant where the aggregate has
  * one. Written by the aggregate's save under its root's version, loaded on access in chunks like an owned collection
  * (`@BatchSize` on the member), deleted with the owner (cascade); a target that is still linked cannot be deleted.
  *
  * A `ListProperty[Ref[T]]` (1.1, WP11b) is the same with a position column: one row `(owner, position, target)` per
  * entry, keyed by `(owner, position)`, duplicates allowed; a change updates the target at a position, inserts the
  * positions added at the end and deletes those cut off.
  */
final class LinkMapping(val owner: EntityMapping, val property: LogicalProperty[Any], val targetSymbol: SymbolId,
                        val table: String, val ownerColumn: String, val targetColumn: String, val batchSize: Option[Int],
                        val positionColumn: Option[String] = None):
  /** An ordered list of references (WP11b). */
  def ordered: Boolean = positionColumn.isDefined
  def name: String = property.name
  def path: String = s"${owner.descriptor.name}.$name"
  def target: EntityMapping = owner.mapping.of(targetSymbol)
  /** `@OrderBy` on a set of references (1.1, WP19), resolved against the target when the statements are built. */
  private[orm] var orderSpec: String | Null = null
  /** The target's columns of `@OrderBy`, ascending or not; empty without it. */
  def order: Vector[(ColumnMapping, Boolean)] =
    if orderSpec == null then Vector.empty else Mapping.orderOf(orderSpec.nn, target, path)
  def quotedTable: String = Mapping.quote(table)
  /** The target column as a query sees it: a reference (`exists(c.roles.each === …)`, `includes`). */
  val targetColumnMapping: ColumnMapping =
    new ColumnMapping(property, targetColumn, new Codec.Reference(targetSymbol, owner.mapping), false)

  def isLoaded(entity: Any): Boolean = property match
    case s: LogicalProperty.SetOf[Any]  => s.writable(entity).get.isLoaded
    case l: LogicalProperty.ListOf[Any] => l.writable(entity).get.isLoaded
    case p                              => throw new IllegalStateException(s"${p.name} is not a link")

  /** Makes the holder not loaded, with `loader` (Property 7.9); a loaded one is emptied first, as a refresh does. */
  def unload(entity: Any, loader: () => Unit): Unit = property match
    case s: LogicalProperty.SetOf[Any] =>
      val h = s.writable(entity).get
      if h.isLoaded && !h.isEmpty then h.clear()
      h.unload(loader)
    case l: LogicalProperty.ListOf[Any] =>
      val h = l.writable(entity).get
      if h.isLoaded && !h.isEmpty then h.clear()
      h.unload(loader)
    case p => throw new IllegalStateException(s"${p.name} is not a link")

  def fill(entity: Any, refs: Vector[Any]): Unit = property match
    case s: LogicalProperty.SetOf[Any]  => s.writable(entity).get.fill(refs)
    case l: LogicalProperty.ListOf[Any] => l.writable(entity).get.fill(refs)
    case p                              => throw new IllegalStateException(s"${p.name} is not a link")

  /** The ids the holder references now: a set's sorted, a list's in its order (WP11b); reading them loads the holder.
    * An empty reference is refused.
    */
  def ids(entity: Any): Vector[UUID] =
    val refs = property match
      case s: LogicalProperty.SetOf[Any]  => s.instance(entity).snapshot
      case l: LogicalProperty.ListOf[Any] => l.instance(entity).snapshot
      case p                              => throw new IllegalStateException(s"${p.name} is not a link")
    val ids = refs.iterator.map { r =>
      r.asInstanceOf[Ref[?]].id.getOrElse(throw new IllegalArgumentException(s"$path holds an empty reference (3.2)"))
    }.toVector
    if ordered then ids else ids.distinct.sorted


/** The mapping of one entity class: its table, its columns (`id` first, then `version` for a root, then the rest in
  * Reflection's order), its owned collections. An owned entity type has exactly one owner type (3.1 rule 2), reached
  * through [[parent]]; owned entities may own entities (rule 4), every level guarded by the root's version.
  */
final class EntityMapping(val mapping: Mapping, val descriptor: ClassDescriptor[Any]):
  Mapping.ancestry(descriptor).foreach(d => Mapping.requireInstances(d.annotations, d.name)) // F-C4-2, ORM009
  val isRoot: Boolean = mapping.isRoot(descriptor)
  val model: PropertyModel[Any] = mapping.resolver.resolve(descriptor)
  private[orm] val definition = mapping.definition(descriptor)

  /** The base of the single-table hierarchy this class belongs to (3.5): the class itself for a base, the base for a
    * concrete subclass (a variant); `None` outside a hierarchy.
    */
  private val hierarchy: Option[ClassDescriptor[Any]] = mapping.hierarchyOf(descriptor)
  private[orm] val rootSource: Option[TableSource] = definition.orElse(hierarchy.flatMap(mapping.definition))
  val immutable: Boolean = rootSource.isDefined || mapping.ownedTable(descriptor).isDefined
  private[orm] lazy val shape: EntityShape = if immutable then new CaseClassShape(this) else new PropertyShape(this)

  /** The base of a single-table hierarchy: its table holds every variant, its columns are theirs together. */
  val isHierarchyBase: Boolean = hierarchy.exists(_.id.value == descriptor.id.value)
  /** A concrete class of a single-table hierarchy: its own columns, its base's table and collections. */
  val isVariant: Boolean = hierarchy.isDefined && !isHierarchyBase
  /** The mapping whose table, statements and row shape this class uses: the hierarchy's base, else this one. */
  def base: EntityMapping = if isVariant then mapping.of(hierarchy.get) else this

  val table: String = rootSource.map(_.tableName).orElse(mapping.ownedTable(descriptor)).getOrElse {
    val d = hierarchy.getOrElse(descriptor)
    d.annotation[Table].map(_.name).getOrElse(Mapping.snake(d.name))
  }
  def quotedTable: String = Mapping.quote(table)

  /** The discriminator column of a hierarchy (3.5), for its base and its variants. */
  val discriminatorColumn: Option[String] = hierarchy.flatMap { h =>
    h.annotation[Discriminator].map(_.column).orElse(mapping.definition(h).flatMap(_.discriminatorColumn))
  }
  /** A variant's value in the discriminator column. */
  val discriminatorValue: Option[String] =
    if isVariant then
      val fromSource = rootSource.flatMap(_.variants.find(_.model.id == descriptor.id).flatMap(_.discriminatorValue)).filter(_.nonEmpty)
      val fromAnn    = descriptor.annotation[Discriminator].map(_.value).filter(_.nonEmpty)
      Some(fromSource.orElse(fromAnn).getOrElse(descriptor.name))
    else None

  /** The class's `@BatchSize`, for references to it (Q-O14). */
  val batchSize: Option[Int] = descriptor.annotation[BatchSize].map(_.size)

  private var cols: Vector[ColumnMapping]        = Vector.empty
  private var colls: Vector[CollectionMapping]   = Vector.empty
  private var lnks: Vector[LinkMapping]          = Vector.empty
  private val linkBuf                            = mutable.ArrayBuffer.empty[LinkMapping]
  private var owning: Option[CollectionMapping]  = None
  private var pointer: LogicalProperty.Scalar[Any] | Null = null
  private var indexMember: LogicalProperty.Scalar[Any] | Null = null
  private var pointerTarget: SymbolId | Null          = null
  private var own: Set[String]                   = Set.empty
  private var merged                             = false
  private var variantList: Vector[EntityMapping] = Vector.empty

  /** The concrete classes of a hierarchy's base, as Reflection's registry describes them (a closed world, 3.5). */
  def variants: Vector[EntityMapping] =
    if isHierarchyBase && !merged then merge()
    variantList

  /** A base's columns are its own, then those only its variants have, which are nullable in the table (3.5). */
  private def merge(): Unit =
    merged = true
    variantList = Reflection.registry.classes
      .filter(c => c.isSubclassOf(descriptor) && c.id.value != descriptor.id.value && c.kind == ClassKind.Class && !c.modifiers.isAbstract)
      .sortBy(_.name).map(mapping.of).toVector
    if variantList.isEmpty then throw new MappingException(s"${descriptor.name}: a @Discriminator base without concrete subclasses (3.5)")
    val values = variantList.flatMap(_.discriminatorValue)
    if values.distinct.size != values.size then throw new MappingException(s"${descriptor.name}: two subclasses have the same discriminator value (3.5)")
    val extra = variantList.flatMap(_.cols).filterNot(c => cols.exists(_.column == c.column)).distinctBy(_.column)
    for v <- variantList; c <- v.cols; e <- extra.find(_.column == c.column) if !(e.codec.sqlType == c.codec.sqlType) do
      throw new MappingException(s"${descriptor.name}: two subclasses map the column ${c.column} with different types (3.5)")
    cols = cols ++ extra

  /** The variant for a row's discriminator value. */
  def variantFor(value: String): EntityMapping =
    variants.find(_.discriminatorValue.contains(value)).getOrElse(
      throw new IllegalStateException(s"${descriptor.name}: no subclass has the discriminator value $value"))

  private var positions: Vector[Int] | Null = null

  /** Where this class's columns are in a row of its table (3.5): a variant's are some of its base's. */
  def rowPositions: Vector[Int] =
    if positions == null then
      val row = base.columns.map(_.column)
      positions = columns.map(c => row.indexOf(c.column))
    positions.nn

  /** Whether a column belongs to this class itself, not only to some variants of its hierarchy (3.5). */
  def ownsColumn(column: String): Boolean = { columns; own.contains(column) }

  def columns: Vector[ColumnMapping]         = { if isHierarchyBase && !merged then merge(); cols }
  def collections: Vector[CollectionMapping] = colls
  /** The many-to-many members (1.1, WP11); a variant has its base's. */
  def links: Vector[LinkMapping]             = if isVariant then base.links else lnks
  /** Every many-to-many member of this aggregate, the root's first, then those of the owned entities in the tree's
    * order: the order of the write statements' link parameters.
    */
  def linkTree: Vector[LinkMapping]          = links ++ tree.flatMap(_.element.links)
  /** The collection that holds this owned entity; `None` for a root. */
  def parent: Option[CollectionMapping]      = if isVariant then base.parent else owning
  /** The aggregate's root type: this one, or the root its owners lead to. */
  def rootMapping: EntityMapping             = if isVariant then base.rootMapping else owning.fold(this)(_.owner.rootMapping)
  /** Whether the aggregate belongs to a tenant (8.1): `@TenantScoped` on its root class or `tenantScoped` in its table source. */
  def tenantScoped: Boolean =
    Mapping.annotatedUp[TenantScoped](rootMapping.descriptor) || rootMapping.rootSource.exists(_.isTenantScoped)
  /** Whether the aggregate belongs to a space of its tenant (2.1, 8.1.1): `@SpaceScoped` on its root class or
    * `isSpaceScoped` in its table source. Kept once known: a session that reads every space asks it per row.
    */
  def spaceScoped: Boolean =
    val r = rootMapping
    if !(r eq this) then r.spaceScoped
    else
      if inSpace == 0 && isRoot then
        inSpace = if Mapping.annotatedUp[SpaceScoped](descriptor) || rootSource.exists(_.isSpaceScoped) then 1 else 2
      inSpace == 1
  private var inSpace = 0
  /** The space of a row that another program writes without one (8.1.1): `default` of the nearest `@SpaceScoped`. */
  def defaultSpace: Option[java.util.UUID] =
    Mapping.ancestry(rootMapping.descriptor).flatMap(_.annotation[SpaceScoped]).headOption.map(_.default).filter(_.nonEmpty).map { text =>
      try java.util.UUID.fromString(text)
      catch case _: IllegalArgumentException =>
        throw new MappingException(s"${rootMapping.descriptor.name}: @SpaceScoped(\"$text\"): the default space is a UUID (8.1.1)")
    }
  def id: ColumnMapping                      = cols(0)
  def version: Option[ColumnMapping]         = if isRoot then Some(cols(1)) else None
  /** The columns other than id and version. */
  def data: Vector[ColumnMapping]            = columns.drop(if isRoot then 2 else 1)
  /** The columns other than id, version and generated ones: kept once known (G3-F3), as `rowPositions` is; a vector
    * is immutable, so a racing first use computes the same value twice and publishes it safely.
    */
  def written: Vector[ColumnMapping] =
    if writtenCols == null then writtenCols = data.filterNot(_.generated)
    writtenCols.nn
  private var writtenCols: Vector[ColumnMapping] | Null = null
  def generated: Vector[ColumnMapping]       = data.filter(_.generated)
  /** Whether a row of the base's table, of this class or a variant, is this class: a variant accepts its own only. */
  def accepts(entity: Any): Boolean          = !isVariant || descriptor.runtimeClass.isInstance(entity)
  /** The eagerly read collections (owned to-one entities), in order: their values follow the columns in a row. */
  def eager: Vector[CollectionMapping]       = colls.filter(_.eager)

  /** Every owned collection of this aggregate, depth first: the order of the write statements' parameters. */
  def tree: Vector[CollectionMapping] = treeBelow(Vector(this))

  /** Its collections and, for a hierarchy's base, those its variants declare themselves (1.1, WP3). */
  private def allCollections: Vector[CollectionMapping] =
    if isHierarchyBase then colls ++ variants.flatMap(v => v.colls.filter(_.owner eq v)) else colls

  private def treeBelow(path: Vector[EntityMapping]): Vector[CollectionMapping] =
    allCollections.flatMap { c =>
      val e = c.element
      if path.exists(_ eq e) then
        throw new MappingException(s"${c.path}: ${e.descriptor.name} contains itself; an aggregate has a fixed depth (5.2), use references for trees")
      c +: e.treeBelow(path :+ e)
    }

  /** The `@ListIndex` member (1.1, F-C4-6), if the class has one. */
  def listIndex: Option[LogicalProperty.Scalar[Any]] = Option(indexMember)

  /** Sets `x`'s `@ListIndex` member to `i`, if it has one: an ordinary write, its listeners told when it changes. */
  def setListIndex(x: Any, i: Int): Unit =
    if indexMember != null then
      indexMember.nn.instance(x) match
        case h: com.anjunar.scalaee.property.Property[Any] @unchecked => if h.get != i then h.set(i)
        case _ => throw new IllegalStateException(s"${descriptor.name}.${indexMember.nn.name}: hold ListIndex.property()")

  /** The `@Owner` member (1.1, 14.3), if the class has one; a variant has its base's. */
  def ownerPointer: Option[LogicalProperty.Scalar[Any]] = if isVariant then base.ownerPointer else Option(pointer)

  /** Whether an owned entity at any level below this one has `@Owner` (WP6): else the session spends nothing on it. */
  def hasOwnerPointers: Boolean =
    if ownersBelow == 0 then ownersBelow = if base.tree.exists(_.element.ownerPointer.isDefined) then 1 else 2
    ownersBelow == 1
  private var ownersBelow = 0

  /** Whether an element of an owned list at any level has `@ListIndex` (F-C4-6): else a save spends nothing on it. */
  def hasListIndexes: Boolean =
    if indexesBelow == 0 then
      val any = base.tree.exists { c =>
        val e = c.element
        c.ordered && (e.listIndex.isDefined || (e.isHierarchyBase && e.variants.exists(_.listIndex.isDefined)))
      }
      indexesBelow = if any then 1 else 2
    indexesBelow == 1
  private var indexesBelow = 0

  /** Whether a `@Required` member is on this class, its variants or any owned entity below (1.1, WP19). */
  def hasRequired: Boolean =
    if requiredBelow == 0 then
      def has(e: EntityMapping) = e.columns.exists(_.required) || (e.isHierarchyBase && e.variants.exists(_.columns.exists(_.required)))
      requiredBelow = if has(base) || base.tree.exists(c => has(c.element)) then 1 else 2
    requiredBelow == 1
  private var requiredBelow = 0
  /** The owner `@Owner` names in `x`, if any (does not load). */
  def ownerOf(x: Any): Option[Any] = ownerPointer.flatMap(p => p.get(x).asInstanceOf[Option[Any]])

  /** Sets `x`'s `@Owner` member, if it has one: an ordinary write, its listeners told (XR-O5 point 4). */
  def setOwner(x: Any, owner: Option[Any]): Unit =
    ownerPointer.foreach { p =>
      val h = p.writable(x).get
      val now = h.get.asInstanceOf[Option[Any]]
      val same = (now, owner) match
        case (Some(a), Some(b)) => a.asInstanceOf[AnyRef] eq b.asInstanceOf[AnyRef]
        case (None, None)       => true
        case _                  => false
      if !same then h.set(owner)
    }

  private[core] def ownedBy(c: CollectionMapping): Unit =
    if indexMember != null && !c.ordered then
      throw new MappingException(s"${descriptor.name}.${indexMember.nn.name}: @ListIndex on an element of ${c.path}, which is no list (F-C4-6)")
    owning match
      case None                         => owning = Some(c)
      case Some(o) if o.path == c.path  => ()
      case Some(o) =>
        throw new MappingException(s"${descriptor.name} is owned by ${o.path} and by ${c.path}; an owned entity type has one owner (3.1 rule 2)")
    if pointer != null then
      val target = Reflection.registry.bySymbol(pointerTarget.nn)
      val ok = target.exists(t => c.owner.descriptor.id.value == t.id.value || c.owner.descriptor.isSubclassOf(t))
      if !ok then
        throw new MappingException(s"${descriptor.name}.${pointer.nn.name}: @Owner points at ${target.fold(pointerTarget.nn.value)(_.name)}, " +
          s"but ${c.path} holds it, so its owner is ${c.owner.descriptor.name} (14.3)")


  private def annotationOf[A](p: LogicalProperty[Any])(using ct: scala.reflect.ClassTag[A]): Option[A] =
    p.annotations.iterator.flatMap(_.instance).collectFirst { case a: A => a }

  private def valueColumn(p: LogicalProperty[Any], element: Type, sorted: Boolean, prefix: String,
                          via: Vector[LogicalProperty.Plain[Any]]): ColumnMapping =
    val codec = Codec.of(element, mapping).filter(c => !c.nullable && Codec.deferredOf(c).isEmpty).getOrElse(
      throw new MappingException(s"${descriptor.name}.${p.name}: no array element type for ${element.show}"))
    new ColumnMapping(p, annotationOf[Column](p).map(_.name).filter(_.nonEmpty).getOrElse(prefix + Mapping.snake(p.name)), new Codec.ArrayOf(codec, sorted), false, via)

  /** The owned entity type behind `t`, if it is one; a root there is an error (use a `Ref`). */
  private def ownedType(member: String, t: Type): Option[SymbolId] = t match
    case Type.Class(sym) if Reflection.registry.bySymbol(sym).exists(mapping.isEntity) =>
      if Reflection.registry.bySymbol(sym).exists(mapping.isRoot) then
        throw new MappingException(s"${descriptor.name}.$member: holds a root; a root is referenced (Ref) or queried, never owned (3.1)")
      Some(sym)
    case _ => None

  private def owned(p: LogicalProperty[Any], holding: Holding, sym: SymbolId): CollectionMapping =
    if isVariant then
      // a variant holds its base's collections; since 1.1 (WP3) also lists and sets of its own, whose rows name the
      // owner's row in the base's table. An owned to-one entity of its own would need a column in every row's JSON.
      base.collections.find(_.name == p.name) match
        case Some(c) => return c
        case None if holding == Holding.One =>
          throw new MappingException(s"${descriptor.name}.${p.name}: an owned to-one entity in a hierarchy is declared on its base (3.5)")
        case None => ()
    val c = new CollectionMapping(this, p, holding, sym, annotationOf[BatchSize](p).map(_.size))
    for n <- annotationOf[Column](p).map(_.name).filter(_.nonEmpty) do c.ownerColumnName = n // F-UP8
    val e = mapping.of(sym)
    for o <- annotationOf[OrderBy](p) do
      if holding != Holding.Set then
        throw new MappingException(s"${c.path}: @OrderBy is for a set; ${if holding == Holding.List then "a list keeps its order in its positions" else "a to-one entity has one element"} (WP19)")
      c.order = Mapping.orderOf(o.value, e, c.path)
    if e.isVariant then
      throw new MappingException(s"${descriptor.name}.${p.name}: owns ${e.descriptor.name}, a subclass in a hierarchy; own its base (3.5)")
    e.ownedBy(c)
    c

  /** The link of a `SetProperty[Ref[T]]` member (WP11) or a `ListProperty[Ref[T]]` (WP11b): a variant's is declared on
    * its base.
    */
  private def link(s: LogicalProperty[Any], target: SymbolId, ordered: Boolean): Unit =
    if isVariant then
      if !base.links.exists(_.name == s.name) then
        throw new MappingException(s"${descriptor.name}.${s.name}: a many-to-many member in a hierarchy is declared on its base (3.5)")
    else
      if !Reflection.registry.bySymbol(target).exists(mapping.isRoot) then
        throw new MappingException(s"${descriptor.name}.${s.name}: a SetProperty[Ref[T]] links roots; ${target.value} is not one (3.2)")
      val ann  = annotationOf[JoinTable](s)
      def named(f: JoinTable => String) = ann.map(f).filter(_.nonEmpty)
      val tbl  = named(_.name).getOrElse(table + "_" + Mapping.snake(s.name))
      val own  = named(_.ownerColumn).getOrElse(Mapping.snake(descriptor.name) + "_id")
      val tgt  = named(_.targetColumn).getOrElse(Mapping.snake(s.name) + "_id")
      val pos  = annotationOf[OrderColumn](s).map(_.name).filter(_.nonEmpty)
      if pos.isDefined && !ordered then
        throw new MappingException(s"${descriptor.name}.${s.name}: @OrderColumn is for a ListProperty[Ref[T]]; a set has no order (WP11b)")
      val position = if ordered then Some(pos.getOrElse("position")) else None
      val names    = Seq(own, tgt, Statements.TenantColumn) ++ position
      if names.distinct.size != names.size then
        throw new MappingException(s"${descriptor.name}.${s.name}: the link table $tbl needs distinct columns for the owner ($own), the target ($tgt)${position.fold("")(p => s", the position ($p)")} and the tenant; name them with @JoinTable${if ordered then " and @OrderColumn" else ""}")
      val l = new LinkMapping(this, s, target, tbl, own, tgt, annotationOf[BatchSize](s).map(_.size), position)
      for o <- annotationOf[OrderBy](s) do
        if ordered then throw new MappingException(s"${l.path}: @OrderBy is for a set; a list keeps its order in its positions (WP19)")
        l.orderSpec = o.value
      linkBuf += l

  /** A scalar's codec: its type's, through its `@Convert` converter, as a JSON document where `@JsonColumn` (WP12). */
  private def scalarCodec(s: LogicalProperty.Scalar[Any], where: String): Codec =
    val plain = annotationOf[Convert](s) match
      case Some(c) => converted(s, c.converter, where)
      case None    => Codec.of(s.valueType, mapping).getOrElse(throw new MappingException(s"$where: no column type for ${s.valueType.show}"))
    if annotationOf[JsonColumn](s).isEmpty then plain
    else plain match
      case Codec.Text                                => Codec.JsonText
      case o: Codec.Optional if o.inner == Codec.Text => new Codec.Optional(Codec.JsonText)
      case _ => throw new MappingException(
          s"$where: @JsonColumn is for a String member (a typed value goes through a ColumnConverter to Json), not ${s.valueType.show}")

  private def isString(t: Type): Boolean = t match
    case Type.Class(s) => s.value == "java/lang/String#" || s.value == "scala/Predef.String#"
    case _             => false

  /** The codec of a member kept through `conv` (WP12): the converter's column type's codec, the member's `Option`
    * outside it.
    */
  private def converted(s: LogicalProperty.Scalar[Any], conv: ColumnConverter[?, ?], where: String): Codec =
    val name = conv.getClass.getSimpleName.stripSuffix("$")
    val (inner, optional) = s.valueType match
      case Type.Applied(Type.Class(o), Seq(arg)) if o.value == "scala/Option#" => (arg, true)
      case other                                                              => (other, false)
    val takes = conv.valueType.tpe
    if !(inner == takes || isString(inner) && isString(takes)) then
      throw new MappingException(s"$where: the converter $name takes ${takes.show}, the member holds ${inner.show}")
    val base = Codec.of(conv.columnType.tpe, mapping).filter(c => !c.nullable).getOrElse(
      throw new MappingException(s"$where: the converter $name stores ${conv.columnType.tpe.show}, which has no column type (a non-optional value)"))
    val c     = conv.asInstanceOf[ColumnConverter[Any, Any]]
    val codec = new Codec.Converted(base, name, v => c.toColumn(v), v => c.fromColumn(v))
    if optional then new Codec.Optional(codec) else codec

  private def refTarget(t: Type): Option[SymbolId] = t match
    case Type.Applied(Type.Class(r), Seq(Type.Class(target))) if r.value == "com/anjunar/scalaee/orm/Ref#" => Some(target)
    case _ => None

  private[core] def complete(): Unit =
    if !mapping.isEntity(descriptor) then throw new MappingException(s"${descriptor.fullName} does not extend Entity")
    if isRoot && Mapping.annotatedUp[SpaceScoped](descriptor) && !Mapping.annotatedUp[TenantScoped](descriptor) ||
        rootSource.exists(s => s.isSpaceScoped && !s.isTenantScoped) then
      throw new MappingException(s"${descriptor.name}: @SpaceScoped needs @TenantScoped too; a space belongs to a tenant (8.1.1)")
    if (descriptor.modifiers.isAbstract || descriptor.kind == ClassKind.Trait) && definition.exists(_.discriminatorColumn.isEmpty) then
      throw new MappingException(s"${descriptor.fullName}: a sealed or abstract table model requires discriminator(...)")
    if immutable && isHierarchyBase then
      val discovered = (
        Reflection.registry.classes.filter(c => c.isSubclassOf(descriptor) && c.id.value != descriptor.id.value && c.kind == ClassKind.Class && !c.modifiers.isAbstract) ++
          definition.toVector.flatMap(_.variants.map(_.model))
      ).distinctBy(_.id.value).sortBy(_.name).toVector
      if discovered.isEmpty then throw new MappingException(s"${descriptor.name}: a @Discriminator base without concrete subclasses (3.5)")
      val vs = discovered.map(mapping.of)
      val discValues = vs.flatMap(_.discriminatorValue)
      if discValues.distinct.size != discValues.size then
        throw new MappingException(s"${descriptor.name}: two subclasses have the same discriminator value (3.5)")
      val idCol = vs.head.id
      val verCol = vs.head.version.toVector
      for v <- vs.tail do
        if v.id.column != idCol.column then
          throw new MappingException(s"${v.descriptor.name}: key column ${v.id.column} differs from ${idCol.column}")
        if v.version.map(_.column) != verCol.headOption.map(_.column) then
          throw new MappingException(s"${v.descriptor.name}: version column differs from ${verCol.headOption.map(_.column).getOrElse("version")}")
      val allData = vs.flatMap(_.data)
      for
        a <- allData
        b <- allData if a.column == b.column && (a.codec.sqlType != b.codec.sqlType || a.localized != b.localized)
      do throw new MappingException(s"${descriptor.name}: two subclasses map the column ${a.column} with different types (3.5)")
      val distinctData = allData.distinctBy(_.column)
      cols = (idCol +: verCol) ++ distinctData
      val sharedRequired = distinctData.map(_.column).filter { colName =>
        vs.forall(v => v.data.exists(c => c.column == colName && !c.codec.nullable))
      }
      own = (Seq(idCol.column) ++ verCol.map(_.column) ++ sharedRequired).toSet
      for d <- discriminatorColumn if cols.exists(_.column == d) do
        throw new MappingException(s"${descriptor.name}: a member maps to the discriminator column $d (3.5)")
      colls = Vector.empty
      definition.foreach { source =>
        val paths = cols.map(_.name).toSet
        source.columnDefinitions.foreach { c =>
          if !paths(c.path.mkString(".")) then throw new MappingException(s"${c.position}: $table has no mapped column ${c.path.mkString(".")}")
        }
      }
      lnks = Vector.empty
      variantList = vs
      merged = true
    else
      val columns     = Vector.newBuilder[ColumnMapping]
      val collections = Vector.newBuilder[CollectionMapping]
      if immutable then caseMembers(model, "", Vector.empty, columns, collections, Vector(descriptor.id))
      else members(model, "", Vector.empty, columns, collections)
      val built = columns.result()
      val keyName = if immutable && isRoot then rootSource.fold("id")(_.keyField) else "id"
      val verName = if immutable && isRoot then rootSource.fold("version")(_.versionField) else "version"
      val idCol = built.find(_.name == keyName).getOrElse(throw new MappingException(s"${descriptor.name} has no $keyName"))
      val verCol = if isRoot then built.find(_.name == verName).toVector else Vector.empty
      if immutable && (idCol.codec != Codec.Uuid || (isRoot && (verCol.size != 1 || verCol.head.codec != Codec.Int8))) then
        throw new MappingException(s"${descriptor.name}: case-class roots require $keyName: UUID and $verName: Long, owned values require id: UUID")
      cols = (idCol +: verCol) ++ built.filterNot(c => c.name == keyName || (isRoot && c.name == verName))
      own = cols.map(_.column).toSet
      for d <- discriminatorColumn if own.contains(d) do
        throw new MappingException(s"${descriptor.name}: a member maps to the discriminator column $d (3.5)")
      colls = collections.result()
      val checkedColumnDefs =
        if isVariant then rootSource.toVector.flatMap(_.variants.filter(_.model.id == descriptor.id).flatMap(_.columns))
        else definition.toVector.flatMap(_.columnDefinitions)
      val paths = cols.map(_.name).toSet
      checkedColumnDefs.foreach { c =>
        if !paths(c.path.mkString(".")) then throw new MappingException(s"${c.position}: $table has no mapped column ${c.path.mkString(".")}")
      }
      lnks = linkBuf.toVector
      if isVariant && pointer != null && base.ownerPointer.isEmpty then
        throw new MappingException(s"${descriptor.name}.${pointer.nn.name}: @Owner in a hierarchy is declared on its base (3.5, 14.3)")

  private def caseMembers(model: PropertyModel[Any], prefix: String, via: Vector[LogicalProperty.Plain[Any]],
      columns: collection.mutable.Builder[ColumnMapping, Vector[ColumnMapping]],
      collections: collection.mutable.Builder[CollectionMapping, Vector[CollectionMapping]], seen: Vector[SymbolId]): Unit =
    val ctor = CaseClassShape.constructor(model.descriptor)
    val keyName = if isRoot then rootSource.fold("id")(_.keyField) else "id"
    val verName = if isRoot then rootSource.fold("version")(_.versionField) else "version"
    val baseDefs = rootSource.toVector.flatMap(_.columnDefinitions)
    val variantDefs =
      if isVariant then rootSource.toVector.flatMap(_.variants.filter(_.model.id == descriptor.id).flatMap(_.columns))
      else Vector.empty
    for parameter <- ctor.parameters do
      val p = model.property(parameter.name) match
        case Some(p: LogicalProperty.Plain[Any]) if p.isReadable && p.isStable && !p.isWritable => p
        case _ => throw new MappingException(s"${model.descriptor.name}.${parameter.name}: a case-class constructor member must be an immutable readable val")
      val path = via.map(_.name) :+ p.name
      val ownOptions = variantDefs.filter(_.path == path)
      val baseOptions = baseDefs.filter(_.path == path)
      if ownOptions.size > 1 then throw new MappingException(s"${ownOptions.last.position}: duplicate column definition for ${path.mkString(".")}")
      if baseOptions.size > 1 then throw new MappingException(s"${baseOptions.last.position}: duplicate column definition for ${path.mkString(".")}")
      val option = ownOptions.headOption.orElse(baseOptions.headOption)
      val defaultName = prefix + Mapping.snake(p.name)
      val name = option.flatMap(_.name).getOrElse(defaultName)
      val where = s"${descriptor.name}.${path.mkString(".")}"
      if path.size == 1 && (p.name == keyName || (isRoot && p.name == verName)) && option.flatMap(_.name).exists(_ != defaultName) then
        throw new MappingException(s"$where: $keyName and $verName cannot be renamed")
      def add(codec: Codec): Unit =
        val isLocalized = option.exists(_.localized)
        if isLocalized && codec.sqlType != "text" then
          throw new MappingException(s"$where: @Localized is for a member stored as text (a String, an enum, a text codec), not ${codec.sqlType} (8.2, D-I4)")
        val deferred = Codec.deferredOf(codec)
        if deferred.isDefined && isLocalized then
          throw new MappingException(s"$where: a deferred value is neither @Localized nor @Generated (WP12b)")
        val column = new ColumnMapping(p, name, codec, generated = false, via, localized = isLocalized)
        column.declaredLength = option.flatMap(_.length)
        column.required = codec.isInstanceOf[Codec.Reference]
        option.flatMap(_.references).foreach { target =>
          codec match
            case ref: Codec.Reference if ref.target == target => ()
            case Codec.Uuid => column.references = Some(target -> false)
            case _ => throw new MappingException(s"$where: references does not match the column's type")
        }
        refTarget(p.valueType).foreach { target =>
          if !Reflection.registry.bySymbol(target).exists(mapping.isRoot) then throw new MappingException(s"$where: reference target ${target.value} is no root")
        }
        for d <- deferred do
          d.holder = if isVariant then this.base else this
          d.column = column.column
        if isLocalized then
          val fallback = option.flatMap(_.localeFallback).filter(_.nonEmpty)
          column.localeChain = ("en" +: fallback.toVector).distinct
          column.localeIndexed = option.exists(_.localeIndexed)
        columns += column

      def registerOwnedVector(element: Type, isDeferred: Boolean): Unit =
        Codec.of(element, mapping) match
          case Some(codec) if !codec.nullable && Codec.deferredOf(codec).isEmpty =>
            val arr = new Codec.ArrayOf(codec, false)
            add(if isDeferred then new Codec.DeferredColumn(arr) else arr)
          case _ => element match
            case Type.Class(symbol) if via.isEmpty =>
              val child = Reflection.registry.bySymbol(symbol).getOrElse(throw new MappingException(s"$where: ${element.show} is not described"))
              if seen.contains(symbol) then throw new MappingException(s"$where: recursive owned value")
              CaseClassShape.constructor(child)
              mapping.registerOwned(child, table + "_" + Mapping.snake(p.name))
              val c = owned(p, Holding.List, symbol)
              c.ownerColumnName = "owner"
              c.deferred = isDeferred
              collections += c
            case _ => throw new MappingException(s"$where: unsupported vector element ${element.show}")

      Codec.of(p.valueType, mapping) match
        case Some(codec) => add(codec)
        case None => p.valueType match
          case Type.Applied(Type.Class(s), Seq(element)) if s.value == "scala/collection/immutable/Vector#" =>
            registerOwnedVector(element, isDeferred = false)
          case Type.Applied(Type.Class(d), Seq(Type.Applied(Type.Class(s), Seq(element))))
              if d.value == "com/anjunar/scalaee/orm/Deferred#" && s.value == "scala/collection/immutable/Vector#" =>
            registerOwnedVector(element, isDeferred = true)
          case Type.Class(symbol) if !seen.contains(symbol) =>
            val embedded = Reflection.registry.bySymbol(symbol).filterNot(mapping.isEntity).getOrElse(throw new MappingException(s"$where: no column type for ${p.valueType.show}"))
            CaseClassShape.constructor(embedded)
            caseMembers(mapping.resolver.resolve(embedded.asInstanceOf[ClassDescriptor[Any]]), prefix + Mapping.snake(p.name) + "_", via :+ p,
              columns, collections, seen :+ symbol)
          case _ => throw new MappingException(s"$where: no column type for ${p.valueType.show}")

  /** The columns and owned collections of a model: the entity's own, or an `@Embedded` member's (`prefix`, `via`). */
  private def members(model: PropertyModel[Any], prefix: String, via: Vector[LogicalProperty.Plain[Any]],
                      columns: collection.mutable.Builder[ColumnMapping, Vector[ColumnMapping]],
                      collections: collection.mutable.Builder[CollectionMapping, Vector[CollectionMapping]]): Unit =
    val embedded = via.nonEmpty
    def where(p: LogicalProperty[Any]) = s"${descriptor.name}.${(via.map(_.name) :+ p.name).mkString(".")}"
    def columnName(p: LogicalProperty[Any], base: String) = annotationOf[Column](p).map(_.name).filter(_.nonEmpty).getOrElse(prefix + base)
    def noOwned(p: LogicalProperty[Any]): Unit =
      if embedded then throw new MappingException(s"${where(p)}: an @Embedded class holds values, not owned entities")
    for p <- model.properties do Mapping.requireInstances(p.annotations, where(p)) // F-C4-2, ORM009
    for p <- model.properties do
      p match
        // left alone (1.1, WP12, A-O2): `@Transient`, and a parameterless `def`, which is derived (F-UP17)
        case x if annotationOf[Transient](x).isDefined => ()
        case x if annotationOf[ListIndex](x).isDefined =>
          x match
            case s: LogicalProperty.Scalar[Any] if !s.isWritable && !embedded && !isRoot && s.valueType.show.stripPrefix("scala.") == "Int" => indexMember = s
            case _ => throw new MappingException(s"${where(x)}: @ListIndex is a ReadOnlyProperty[Int] (ListIndex.property()) of an owned list's element (F-C4-6)")
        case d: LogicalProperty.Plain[Any] if !d.isWritable && !d.isStable && annotationOf[Embedded](d).isEmpty => ()
        case s: LogicalProperty.Scalar[Any] if annotationOf[Owner](s).isDefined =>
          if embedded then throw new MappingException(s"${where(s)}: @Owner in an @Embedded class; it belongs to the owned entity (14.3)")
          if isRoot then
            throw new MappingException(s"${where(s)}: @Owner on a root; a root has no owner, and references between aggregates keep no other side (3.1 rule 3, 14.3)")
          if !s.isWritable then throw new MappingException(s"${where(s)}: @Owner is a Property[Option[O]] (14.3)")
          val target = s.valueType match
            case Type.Applied(Type.Class(o), Seq(Type.Class(t))) if o.value == "scala/Option#" &&
                Reflection.registry.bySymbol(t).exists(mapping.isEntity) => t
            case Type.Applied(Type.Class(o), Seq(Type.Applied(Type.Class(r), _))) if o.value == "scala/Option#" &&
                r.value == "com/anjunar/scalaee/orm/Ref#" =>
              throw new MappingException(s"${where(s)}: @Owner is never a Ref; references between aggregates keep no other side (3.1 rule 3, 14.3)")
            case other =>
              throw new MappingException(s"${where(s)}: @Owner is a Property[Option[O]] of the owner's entity class, not ${other.show} (14.3)")
          if pointer != null then throw new MappingException(s"${where(s)}: a second @Owner; ${descriptor.name} has one owner (3.1 rule 2)")
          pointer = s
          pointerTarget = target

        case s: LogicalProperty.Scalar[Any] if s.isWritable =>
          val one = s.valueType match
            case Type.Applied(Type.Class(o), Seq(arg)) if o.value == "scala/Option#" => ownedType(s.name, arg)
            case other                                                              => ownedType(s.name, other).map { _ =>
                throw new MappingException(s"${where(s)}: an owned to-one entity is a Property[Option[${other.show}]] (3.1)")
              }
          one match
            case Some(sym) => noOwned(s); collections += owned(s, Holding.One, sym)
            case None =>
              val codec = scalarCodec(s, where(s))
              val base = codec match
                case _: Codec.Reference => Mapping.snake(s.name) + "_id"
                case _                  => Mapping.snake(s.name)
              val generated = annotationOf[Generated](s).isDefined
              val localized = annotationOf[Localized](s).isDefined
              // any type stored as text (D-I4): String, an enum, a codec of WP12 whose column is text; optional or not
              if localized && codec.sqlType != "text" then
                throw new MappingException(s"${where(s)}: @Localized is for a member stored as text (a String, an enum, a text codec), not ${codec.sqlType} (8.2, D-I4)")
              val deferred = Codec.deferredOf(codec)
              if deferred.isDefined && (localized || generated) then
                throw new MappingException(s"${where(s)}: a deferred value is neither @Localized nor @Generated (WP12b)")
              val column = new ColumnMapping(s, columnName(s, base), codec, generated, via, localized)
              if annotationOf[Required](s).isDefined then
                if !codec.nullable then
                  throw new MappingException(s"${where(s)}: @Required is for a Ref or an Option; a ${s.valueType.show} always holds a value (WP19)")
                column.required = true
              for r <- annotationOf[References](s) do
                val uuid = codec match
                  case Codec.Uuid                    => true
                  case o: Codec.Optional => o.inner == Codec.Uuid
                  case _                             => false
                if !uuid then throw new MappingException(s"${where(s)}: @References is on a UUID or Option[UUID] member, a plain id (WP19, D-S1)")
                val target = Reflection.registry.forClass(r.target).filter(mapping.isEntity).getOrElse(
                  throw new MappingException(s"${where(s)}: @References names ${r.target.getName}, which is not a mapped entity (WP19, D-S1)"))
                column.references = Some((target.id, r.onDelete == OnDelete.Cascade))
              for d <- deferred do
                d.holder = this
                d.column = column.column
              if localized then
                val ann      = annotationOf[Localized](s).get
                val fallback = Option(ann.fallback).filter(_.nonEmpty).orElse(descriptor.annotation[Localized].map(_.fallback).filter(_.nonEmpty))
                column.localeChain = ("en" +: fallback.toVector).distinct
                column.localeIndexed = ann.indexed
              columns += column
        case l: LogicalProperty.ListOf[Any] if l.isWritable =>
          if refTarget(l.elementType).isDefined then
            if embedded then throw new MappingException(s"${where(l)}: an @Embedded class holds values, not lists of references (WP11b)")
            link(l, refTarget(l.elementType).get, ordered = true)
          else ownedType(l.name, l.elementType) match
            case Some(sym) => noOwned(l); collections += owned(l, Holding.List, sym)
            case None      => columns += valueColumn(l, l.elementType, sorted = false, prefix, via)
        case s: LogicalProperty.SetOf[Any] if s.isWritable && refTarget(s.elementType).isDefined =>
          if embedded then throw new MappingException(s"${where(s)}: an @Embedded class holds values, not many-to-many members (WP11)")
          link(s, refTarget(s.elementType).get, ordered = false)
        case s: LogicalProperty.SetOf[Any] if s.isWritable =>
          ownedType(s.name, s.elementType) match
            case Some(sym) => noOwned(s); collections += owned(s, Holding.Set, sym)
            case None      => columns += valueColumn(s, s.elementType, sorted = true, prefix, via)
        case x: LogicalProperty.MapOf[Any] if x.isWritable =>
          val key = x.keyType match
            case Type.Class(k) => k.value
            case _             => ""
          if key != "java/lang/String#" && key != "scala/Predef.String#" then
            throw new MappingException(s"${where(x)}: a map is a jsonb column and needs String keys, not ${x.keyType.show}")
          if ownedType(x.name, x.valueType).isDefined then
            throw new MappingException(s"${where(x)}: a map of owned entities is not mapped; use a list or a set of them")
          val value = Codec.of(x.valueType, mapping).filter(c => !c.isInstanceOf[Codec.Reference]).getOrElse(
            throw new MappingException(s"${where(x)}: no jsonb value type for ${x.valueType.show}"))
          columns += new ColumnMapping(x, columnName(x, Mapping.snake(x.name)), new Codec.JsonbMap(value), false, via)
        case e: LogicalProperty.Plain[Any] if annotationOf[Embedded](e).isDefined =>
          val d = e.valueType match
            case Type.Class(sym) => Reflection.registry.bySymbol(sym)
            case _               => None
          val cd = d match
            case Some(c: ClassDescriptor[?]) if !mapping.isEntity(c) => c.asInstanceOf[ClassDescriptor[Any]]
            case _ =>
              throw new MappingException(s"${where(e)}: @Embedded needs a class described by Reflection (@reflect) that is not an entity")
          if !e.isStable then throw new MappingException(s"${where(e)}: an @Embedded member is a val (Property 13.6)")
          members(mapping.resolver.resolve(cd), prefix + Mapping.snake(e.name) + "_", via :+ e, columns, collections)
        case other =>
          throw new MappingException(s"${where(other)}: a ${other.kindName} member is not mapped")

  /** A fresh instance of the mutable shape to fill from a row. */
  def newInstance(): Any = shape.emptyInstance()

  def idOf(entity: Any): UUID = id.value(entity).asInstanceOf[UUID]

  override def toString: String = s"EntityMapping(${descriptor.name} -> $table)"
