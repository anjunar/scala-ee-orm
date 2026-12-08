package com.anjunar.scalaee.orm.core

import java.util.UUID

import scala.collection.mutable

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.resolution.{LogicalProperty, PropertyModel, PropertyResolver}
import com.anjunar.scalaee.reflection.{ClassDescriptor, ClassKind, EnumDescriptor, Reflection, SymbolId, Type}

/** The relational mapping of entity classes (docs/ARCHITECTURE.md 3), derived from their types through Reflection and
  * Property's resolution engine; annotations only deviate (3.6). AP0 covers the Order slice: scalar columns, `Option`
  * for nullable ones, Scala 3 enums as text, references, owned entities in a `ListProperty` of a root (one level, see
  * [[EntityMapping]]). Value arrays, `jsonb`, embedded classes, sets and maps of entities and inheritance are phase 1
  * items not built here.
  */
final class Mapping(val resolver: PropertyResolver):
  private val byClass = mutable.HashMap.empty[String, EntityMapping]

  def of(d: ClassDescriptor[?]): EntityMapping =
    byClass.get(d.id.value) match
      case Some(m) => m
      case None =>
        val m = new EntityMapping(this, d.asInstanceOf[ClassDescriptor[Any]])
        byClass(d.id.value) = m
        m.complete()
        m

  def of(symbol: SymbolId): EntityMapping =
    of(Reflection.registry.bySymbol(symbol).getOrElse(throw new MappingException(s"${symbol.value} is not described by Reflection")))

  private val rootDescriptor   = Reflection.of[Root]
  private val entityDescriptor = Reflection.of[Entity]

  def isRoot(d: ClassDescriptor[?]): Boolean   = d.isSubclassOf(rootDescriptor)
  def isEntity(d: ClassDescriptor[?]): Boolean = d.isSubclassOf(entityDescriptor)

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

/** How a column's value travels: its SQL type (for `jsonb_to_recordset` and casts), its JSON form both ways. */
sealed trait Codec:
  def sqlType: String
  def nullable: Boolean = false
  /** The property's value as JSON, for a statement's parameters and for snapshots. */
  def encode(value: Any): Json
  /** The value of a row's JSON. `refs` binds a reference to the session that read it. */
  def decode(json: Json, refs: RefBinder): Any

trait RefBinder:
  def bind(target: EntityMapping, id: UUID): Ref[?]

object Codec:
  private def str(j: Json, what: String): String = j match
    case Json.Str(s) => s
    case other       => throw new IllegalStateException(s"expected a string for $what, got $other")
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
    def decode(j: Json, r: RefBinder) = num(j, "int4").toBigDecimal.toIntExact
  object Int8 extends Codec:
    def sqlType                    = "int8"
    def encode(v: Any): Json       = Json.Num(v.asInstanceOf[Long])
    def decode(j: Json, r: RefBinder) = num(j, "int8").toBigDecimal.toLongExact
  object Float8 extends Codec:
    def sqlType                    = "float8"
    def encode(v: Any): Json       = Json.Num(v.asInstanceOf[Double])
    def decode(j: Json, r: RefBinder) = num(j, "float8").toDouble
  object Bool extends Codec:
    def sqlType                    = "bool"
    def encode(v: Any): Json       = Json.Bool(v.asInstanceOf[Boolean])
    def decode(j: Json, r: RefBinder) = j match
      case Json.Bool(b) => b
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
    def decode(j: Json, r: RefBinder) = java.time.OffsetDateTime.parse(str(j, "timestamptz")).toInstant
  object LocalDate extends Codec:
    def sqlType                    = "date"
    def encode(v: Any): Json       = Json.Str(v.toString)
    def decode(j: Json, r: RefBinder) = java.time.LocalDate.parse(str(j, "date"))

  /** A Scala 3 enum without parameters: `text`, the case's name (3.4). */
  final class EnumText(e: EnumDescriptor[Any]) extends Codec:
    private val byName = e.cases.flatMap(c => c.value.map(v => c.name -> v)).toMap
    private val names  = e.cases.flatMap(c => c.value.map(v => v -> c.name)).toMap
    def sqlType                    = "text"
    def encode(v: Any): Json       = Json.Str(names.getOrElse(v, throw new IllegalArgumentException(s"$v is not a case of ${e.name}")))
    def decode(j: Json, r: RefBinder) =
      val n = str(j, e.name)
      byName.getOrElse(n, throw new IllegalStateException(s"$n is not a case of ${e.name}"))

  /** `Option[T]`: the same column, nullable. */
  final class Optional(inner: Codec) extends Codec:
    def sqlType                    = inner.sqlType
    override def nullable          = true
    def encode(v: Any): Json       = v.asInstanceOf[Option[Any]].fold(Json.Null)(inner.encode)
    def decode(j: Json, r: RefBinder) = if j == Json.Null then None else Some(inner.decode(j, r))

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
    "java/time/LocalDate#" -> LocalDate
  )

  /** The codec of a value type, or `None` where the type is not a column of AP0. */
  def of(t: Type, mapping: Mapping): Option[Codec] = t match
    case Type.Class(s) =>
      bySymbol.get(s.value).orElse:
        Reflection.registry.bySymbol(s) match
          case Some(e: EnumDescriptor[?]) => Some(new EnumText(e.asInstanceOf[EnumDescriptor[Any]]))
          case _                          => None
    case Type.Applied(Type.Class(s), Seq(arg)) if s.value == "scala/Option#" =>
      of(arg, mapping).filterNot(_.nullable).map(new Optional(_))
    case Type.Applied(Type.Class(s), Seq(Type.Class(target))) if s.value == "com/anjunar/scalaee/orm/Ref#" =>
      Some(new Reference(target, mapping))
    case _ => None

/** A column of an entity's table. */
final class ColumnMapping(val property: LogicalProperty.Scalar[Any], val column: String, val codec: Codec, val generated: Boolean):
  def name: String        = property.name
  def quoted: String      = Mapping.quote(column)
  def read(entity: Any): Json = codec.encode(property.get(entity))
  def write(entity: Any, value: Any): Unit = property.writable(entity).get.set(value)

/** An owned collection: the elements' table carries the owner's key and a `position` (3.1, 3.6). */
final class CollectionMapping(val owner: EntityMapping, val property: LogicalProperty.ListOf[Any], elementSymbol: SymbolId, val batchSize: Option[Int]):
  def name: String = property.name
  def path: String = s"${owner.descriptor.name}.$name"
  def element: EntityMapping = owner.mapping.of(elementSymbol)
  def ownerColumn: String    = Mapping.snake(owner.descriptor.name) + "_id"
  def holder(entity: Any)    = property.writable(entity).get

/** The mapping of one entity class: its table, its columns (`id` first, then `version` for a root, then the rest in
  * Reflection's order), its owned collections.
  *
  * AP0 limit: an owned entity has no owned collections of its own, so that every load step and every save reaches the
  * root in one join (4.2's version check, 5.2's guard). Deeper aggregates are phase 1.
  */
final class EntityMapping(val mapping: Mapping, val descriptor: ClassDescriptor[Any]):
  val isRoot: Boolean = mapping.isRoot(descriptor)
  val model: PropertyModel[Any] = mapping.resolver.resolve(descriptor)

  val table: String = descriptor.annotation[Table].map(_.name).getOrElse(Mapping.snake(descriptor.name))
  def quotedTable: String = Mapping.quote(table)

  /** The class's `@BatchSize`, for references to it (Q-O14). */
  val batchSize: Option[Int] = descriptor.annotation[BatchSize].map(_.size)

  private var cols: Vector[ColumnMapping]        = Vector.empty
  private var colls: Vector[CollectionMapping]   = Vector.empty

  def columns: Vector[ColumnMapping]         = cols
  def collections: Vector[CollectionMapping] = colls
  def id: ColumnMapping                      = cols(0)
  def version: Option[ColumnMapping]         = if isRoot then Some(cols(1)) else None
  /** The columns other than id and version. */
  def data: Vector[ColumnMapping]            = cols.drop(if isRoot then 2 else 1)
  def written: Vector[ColumnMapping]         = data.filterNot(_.generated)
  def generated: Vector[ColumnMapping]       = data.filter(_.generated)

  private def annotationOf[A](p: LogicalProperty[Any])(using ct: scala.reflect.ClassTag[A]): Option[A] =
    p.annotations.iterator.flatMap(_.instance).collectFirst { case a: A => a }

  private[core] def complete(): Unit =
    if !mapping.isEntity(descriptor) then throw new MappingException(s"${descriptor.fullName} does not extend Entity")
    val columns     = Vector.newBuilder[ColumnMapping]
    val collections = Vector.newBuilder[CollectionMapping]
    for p <- model.properties do
      p match
        case s: LogicalProperty.Scalar[Any] if s.isWritable =>
          val codec = Codec.of(s.valueType, mapping).getOrElse(
            throw new MappingException(s"${descriptor.name}.${s.name}: no column type for ${s.valueType.show} in AP0"))
          val base = codec match
            case _: Codec.Reference => Mapping.snake(s.name) + "_id"
            case _                  => Mapping.snake(s.name)
          val column = annotationOf[Column](s).map(_.name).getOrElse(base)
          columns += new ColumnMapping(s, column, codec, annotationOf[Generated](s).isDefined)
        case l: LogicalProperty.ListOf[Any] if l.isWritable =>
          l.elementType match
            case Type.Class(sym) if Reflection.registry.bySymbol(sym).exists(mapping.isEntity) =>
              if !isRoot then
                throw new MappingException(s"${descriptor.name}.${l.name}: an owned entity with owned collections is not in AP0")
              if Reflection.registry.bySymbol(sym).exists(mapping.isRoot) then
                throw new MappingException(s"${descriptor.name}.${l.name}: a list of roots; use a list of Ref (phase 1) or a query")
              collections += new CollectionMapping(this, l, sym, annotationOf[BatchSize](l).map(_.size).orElse(None))
            case other =>
              throw new MappingException(s"${descriptor.name}.${l.name}: a list of ${other.show} (an array column) is not in AP0")
        case other =>
          throw new MappingException(s"${descriptor.name}.${other.name}: a ${other.kindName} member is not mapped in AP0")
    val built = columns.result()
    val idCol = built.find(_.name == "id").getOrElse(throw new MappingException(s"${descriptor.name} has no id"))
    val verCol = if isRoot then built.find(_.name == "version").toVector else Vector.empty
    cols = (idCol +: verCol) ++ built.filterNot(c => c.name == "id" || c.name == "version")
    colls = collections.result()

  def newInstance(): Any =
    descriptor.constructors.find(_.parameters.isEmpty).getOrElse(
      throw new MappingException(s"${descriptor.name} needs a constructor without parameters")).newInstance()

  def idOf(entity: Any): UUID = id.property.get(entity).asInstanceOf[UUID]

  override def toString: String = s"EntityMapping(${descriptor.name} -> $table)"
