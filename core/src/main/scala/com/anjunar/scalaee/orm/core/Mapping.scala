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
    case other         => throw new MappingException(s"no codec for the SQL type $other")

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
                          val via: Vector[LogicalProperty.Plain[Any]] = Vector.empty):
  def name: String        = (via.map(_.name) :+ property.name).mkString(".")
  def quoted: String      = Mapping.quote(column)
  private def holderOf(entity: Any): Any = via.foldLeft(entity)((x, p) => p.get(x))
  def read(owner: Any): Json =
    val entity = holderOf(owner)
    property match
    case s: LogicalProperty.Scalar[Any] => codec.encode(s.get(entity))
    case l: LogicalProperty.ListOf[Any] => codec.encode(l.instance(entity).snapshot)
    case s: LogicalProperty.SetOf[Any]  => codec.encode(s.instance(entity).snapshot)
    case m: LogicalProperty.MapOf[Any]  => codec.encode(m.instance(entity).snapshot)
    case p                              => throw new IllegalStateException(s"${p.name} is not a column")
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
  def ownerColumn: String    = Mapping.snake(owner.descriptor.name) + "_id"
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
    case p                              => throw new IllegalStateException(s"${p.name} is not a collection")

  def setElements(entity: Any, xs: Vector[Any]): Unit = property match
    case l: LogicalProperty.ListOf[Any] => l.writable(entity).get.setAll(xs)
    case s: LogicalProperty.SetOf[Any]  => s.writable(entity).get.setAll(xs)
    case s: LogicalProperty.Scalar[Any] => s.writable(entity).get.set(xs.headOption)
    case p                              => throw new IllegalStateException(s"${p.name} is not a collection")

/** The mapping of one entity class: its table, its columns (`id` first, then `version` for a root, then the rest in
  * Reflection's order), its owned collections. An owned entity type has exactly one owner type (3.1 rule 2), reached
  * through [[parent]]; owned entities may own entities (rule 4), every level guarded by the root's version.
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
  private var owning: Option[CollectionMapping]  = None

  def columns: Vector[ColumnMapping]         = cols
  def collections: Vector[CollectionMapping] = colls
  /** The collection that holds this owned entity; `None` for a root. */
  def parent: Option[CollectionMapping]      = owning
  /** The aggregate's root type: this one, or the root its owners lead to. */
  def rootMapping: EntityMapping             = owning.fold(this)(_.owner.rootMapping)
  def id: ColumnMapping                      = cols(0)
  def version: Option[ColumnMapping]         = if isRoot then Some(cols(1)) else None
  /** The columns other than id and version. */
  def data: Vector[ColumnMapping]            = cols.drop(if isRoot then 2 else 1)
  def written: Vector[ColumnMapping]         = data.filterNot(_.generated)
  def generated: Vector[ColumnMapping]       = data.filter(_.generated)
  /** The eagerly read collections (owned to-one entities), in order: their values follow the columns in a row. */
  def eager: Vector[CollectionMapping]       = colls.filter(_.eager)

  /** Every owned collection of this aggregate, depth first: the order of the write statements' parameters. */
  def tree: Vector[CollectionMapping] = treeBelow(Vector(this))

  private def treeBelow(path: Vector[EntityMapping]): Vector[CollectionMapping] =
    colls.flatMap { c =>
      val e = c.element
      if path.exists(_ eq e) then
        throw new MappingException(s"${c.path}: ${e.descriptor.name} contains itself; an aggregate has a fixed depth (5.2), use references for trees")
      c +: e.treeBelow(path :+ e)
    }

  private[core] def ownedBy(c: CollectionMapping): Unit = owning match
    case None                         => owning = Some(c)
    case Some(o) if o.path == c.path  => ()
    case Some(o) =>
      throw new MappingException(s"${descriptor.name} is owned by ${o.path} and by ${c.path}; an owned entity type has one owner (3.1 rule 2)")

  private def annotationOf[A](p: LogicalProperty[Any])(using ct: scala.reflect.ClassTag[A]): Option[A] =
    p.annotations.iterator.flatMap(_.instance).collectFirst { case a: A => a }

  private def valueColumn(p: LogicalProperty[Any], element: Type, sorted: Boolean, prefix: String,
                          via: Vector[LogicalProperty.Plain[Any]]): ColumnMapping =
    val codec = Codec.of(element, mapping).filter(c => !c.nullable).getOrElse(
      throw new MappingException(s"${descriptor.name}.${p.name}: no array element type for ${element.show}"))
    new ColumnMapping(p, annotationOf[Column](p).map(_.name).getOrElse(prefix + Mapping.snake(p.name)), new Codec.ArrayOf(codec, sorted), false, via)

  /** The owned entity type behind `t`, if it is one; a root there is an error (use a `Ref`). */
  private def ownedType(member: String, t: Type): Option[SymbolId] = t match
    case Type.Class(sym) if Reflection.registry.bySymbol(sym).exists(mapping.isEntity) =>
      if Reflection.registry.bySymbol(sym).exists(mapping.isRoot) then
        throw new MappingException(s"${descriptor.name}.$member: holds a root; a root is referenced (Ref) or queried, never owned (3.1)")
      Some(sym)
    case _ => None

  private def owned(p: LogicalProperty[Any], holding: Holding, sym: SymbolId): CollectionMapping =
    val c = new CollectionMapping(this, p, holding, sym, annotationOf[BatchSize](p).map(_.size))
    val e = mapping.of(sym)
    e.ownedBy(c)
    c

  private[core] def complete(): Unit =
    if !mapping.isEntity(descriptor) then throw new MappingException(s"${descriptor.fullName} does not extend Entity")
    val columns     = Vector.newBuilder[ColumnMapping]
    val collections = Vector.newBuilder[CollectionMapping]
    members(model, "", Vector.empty, columns, collections)
    val built = columns.result()
    val idCol = built.find(_.name == "id").getOrElse(throw new MappingException(s"${descriptor.name} has no id"))
    val verCol = if isRoot then built.find(_.name == "version").toVector else Vector.empty
    cols = (idCol +: verCol) ++ built.filterNot(c => c.name == "id" || c.name == "version")
    colls = collections.result()

  /** The columns and owned collections of a model: the entity's own, or an `@Embedded` member's (`prefix`, `via`). */
  private def members(model: PropertyModel[Any], prefix: String, via: Vector[LogicalProperty.Plain[Any]],
                      columns: collection.mutable.Builder[ColumnMapping, Vector[ColumnMapping]],
                      collections: collection.mutable.Builder[CollectionMapping, Vector[CollectionMapping]]): Unit =
    val embedded = via.nonEmpty
    def where(p: LogicalProperty[Any]) = s"${descriptor.name}.${(via.map(_.name) :+ p.name).mkString(".")}"
    def columnName(p: LogicalProperty[Any], base: String) = annotationOf[Column](p).map(_.name).getOrElse(prefix + base)
    def noOwned(p: LogicalProperty[Any]): Unit =
      if embedded then throw new MappingException(s"${where(p)}: an @Embedded class holds values, not owned entities")
    for p <- model.properties do
      p match
        case s: LogicalProperty.Scalar[Any] if s.isWritable =>
          val one = s.valueType match
            case Type.Applied(Type.Class(o), Seq(arg)) if o.value == "scala/Option#" => ownedType(s.name, arg)
            case other                                                              => ownedType(s.name, other).map { _ =>
                throw new MappingException(s"${where(s)}: an owned to-one entity is a Property[Option[${other.show}]] (3.1)")
              }
          one match
            case Some(sym) => noOwned(s); collections += owned(s, Holding.One, sym)
            case None =>
              val codec = Codec.of(s.valueType, mapping).getOrElse(
                throw new MappingException(s"${where(s)}: no column type for ${s.valueType.show}"))
              val base = codec match
                case _: Codec.Reference => Mapping.snake(s.name) + "_id"
                case _                  => Mapping.snake(s.name)
              val generated = annotationOf[Generated](s).isDefined
              if generated && !isRoot then
                throw new MappingException(s"${where(s)}: @Generated is read back for roots only in 1.0")
              columns += new ColumnMapping(s, columnName(s, base), codec, generated, via)
        case l: LogicalProperty.ListOf[Any] if l.isWritable =>
          ownedType(l.name, l.elementType) match
            case Some(sym) => noOwned(l); collections += owned(l, Holding.List, sym)
            case None      => columns += valueColumn(l, l.elementType, sorted = false, prefix, via)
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

  private val constructor = descriptor.constructors.find(_.parameters.isEmpty)

  /** A fresh instance to fill from a row: constructed without drawing an id (G3-F2), which the row's id replaces. */
  def newInstance(): Any =
    val c = constructor.getOrElse(throw new MappingException(s"${descriptor.name} needs a constructor without parameters"))
    Uuid7.whileFilling(c.newInstance())

  def idOf(entity: Any): UUID = id.property.asInstanceOf[LogicalProperty.Scalar[Any]].get(entity).asInstanceOf[UUID]

  override def toString: String = s"EntityMapping(${descriptor.name} -> $table)"
