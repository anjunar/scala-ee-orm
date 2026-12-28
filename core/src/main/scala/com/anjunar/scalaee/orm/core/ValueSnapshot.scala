package com.anjunar.scalaee.orm.core

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.{Deferred, ValidationFailed, Violation}

import java.util.UUID
import scala.collection.mutable

/** An immutable aggregate's comparison baseline. Encoded column values are stable even if a supported scalar holds
  * a mutable array. Deferred values and deferred owned vectors are compared by reference identity until replaced,
  * so loading or saving other columns never triggers a lazy read.
  */
private[orm] final case class ValueSnapshot(
    id: UUID,
    version: Option[Long],
    columns: Map[String, Json],
    owned: Map[String, Vector[ValueSnapshot]],
    discriminator: Option[(String, String)] = None,
    deferredColumns: Map[String, (ColumnMapping, Any)] = Map.empty,
    deferredOwned: Map[String, (CollectionMapping, AnyRef)] = Map.empty
)

private[orm] object ValueSnapshot:
  def sameDeferredValue(was: Any, now: Any): Boolean = (was, now) match
    case (Some(a), Some(b)) => a.asInstanceOf[AnyRef] eq b.asInstanceOf[AnyRef]
    case (None, None)       => true
    case (a: AnyRef, b: AnyRef) => a eq b
    case _                  => false

  def snapshotElements(c: CollectionMapping, elements: Vector[Any], validate: Boolean): Vector[ValueSnapshot] =
    val ids = mutable.HashSet.empty[UUID]
    elements.zipWithIndex.map { (child, i) =>
      val v = captureEntity(c.element, child, s"${c.name}[$i].", validate, mutable.HashMap(c -> ids), Vector.newBuilder[Violation])
      v
    }

  private def captureEntity(
      mapping: EntityMapping,
      entity: Any,
      path: String,
      validate: Boolean,
      seen: mutable.HashMap[CollectionMapping, mutable.HashSet[UUID]],
      violations: mutable.Builder[Violation, Vector[Violation]]
  ): ValueSnapshot =
    val id = mapping.idOf(entity)
    if validate then mapping.columns.filter(c => c.required && c.isEmpty(entity)).foreach { c =>
      violations += Violation(path + c.name, "is required")
    }
    val columns = mapping.written.filterNot(_.deferred).map(c => c.column -> c.read(entity)).toMap
    val deferredCols = mapping.written.filter(_.deferred).map(c => c.column -> (c -> c.value(entity))).toMap
    val version = mapping.version.map(_.value(entity).asInstanceOf[Long])
    val disc = mapping.discriminatorColumn.flatMap(col => mapping.discriminatorValue.map(col -> _))
    val eagerOwned = mapping.collections.filterNot(_.deferred).map { c =>
      val ids = seen.getOrElseUpdate(c, mutable.HashSet.empty)
      val children = c.elements(entity).zipWithIndex.map { (child, i) =>
        val v = captureEntity(c.element, child, s"$path${c.name}[$i].", validate, seen, violations)
        if !ids.add(v.id) then throw IllegalArgumentException(s"${c.path}: ${v.id} occurs twice in the aggregate")
        v
      }
      c.name -> children
    }.toMap
    val lazyOwned = mapping.collections.filter(_.deferred).map { c =>
      val holder = c.property.asInstanceOf[com.anjunar.scalaee.property.resolution.LogicalProperty.Plain[Any]].get(entity).asInstanceOf[AnyRef]
      c.name -> (c -> holder)
    }.toMap
    ValueSnapshot(id, version, columns, eagerOwned, disc, deferredCols, lazyOwned)

  def capture(m: EntityMapping, value: Any, validate: Boolean = false): ValueSnapshot =
    val seen = mutable.HashMap.empty[CollectionMapping, mutable.HashSet[UUID]]
    val violations = Vector.newBuilder[Violation]
    val result = captureEntity(m, value, "", validate, seen, violations)
    val errors = violations.result()
    if errors.nonEmpty then throw new ValidationFailed(m.descriptor.name, result.id, errors)
    result

/** The difference of two constructor values in the existing aggregate statement protocol: one root record, then
  * the delete, update and insert records per collection in the statement's tree order.
  */
private[orm] final class ValueDiff(statements: AggregateStatements, before: Option[ValueSnapshot], after: ValueSnapshot):
  val inserting: Boolean = before.isEmpty
  private val tree = statements.tree
  private val deletes = Array.fill(tree.size)(mutable.ArrayBuffer.empty[Json])
  private val updates = Array.fill(tree.size)(mutable.ArrayBuffer.empty[Json])
  private val inserts = Array.fill(tree.size)(mutable.ArrayBuffer.empty[Json])
  private val deletedIds = Array.fill(tree.size)(mutable.HashSet.empty[UUID])
  private val insertedIds = Array.fill(tree.size)(mutable.HashSet.empty[UUID])

  private def obj(fields: Iterable[(String, Json)]): Json = new Json.Obj(fields.toVector)

  private def encodeDeferred(entry: (ColumnMapping, Any)): Json =
    val (col, raw) = entry
    col.codec.encode(raw)

  private def columnJson(c: ColumnMapping, snap: ValueSnapshot, includeDeferred: Boolean): Option[Json] =
    if c.deferred then
      if includeDeferred then snap.deferredColumns.get(c.column).map(encodeDeferred).orElse(Some(Json.Null))
      else None
    else Some(snap.columns.getOrElse(c.column, Json.Null))

  private def changes(m: EntityMapping, old: ValueSnapshot, current: ValueSnapshot): Vector[String] =
    m.written.iterator.filter { c =>
      if c.deferred then
        (old.deferredColumns.get(c.column), current.deferredColumns.get(c.column)) match
          case (Some((_, was)), Some((_, now))) => !ValueSnapshot.sameDeferredValue(was, now)
          case (None, None)                     => false
          case _                                => true
      else old.columns.getOrElse(c.column, Json.Null) != current.columns.getOrElse(c.column, Json.Null)
    }.map(_.column).toVector

  private def row(mapping: EntityMapping, current: ValueSnapshot, changedSet: Set[String], isInsert: Boolean): Vector[(String, Json)] =
    val writtenFields = mapping.written.flatMap { c =>
      columnJson(c, current, includeDeferred = isInsert || changedSet.contains(c.column)).map(c.column -> _)
    }
    (mapping.id.column -> Json.Str(current.id.toString)) +: (current.discriminator.map((d, v) => d -> Json.Str(v)).toVector ++ writtenFields)

  private def childRow(c: CollectionMapping, owner: UUID, value: ValueSnapshot, position: Int, mask: Option[Vector[String]]): Json =
    val changedSet = mask.fold(Set.empty[String])(_.toSet)
    obj(row(c.element, value, changedSet, isInsert = mask.isEmpty) ++ Vector("__owner" -> Json.Str(owner.toString), "position" -> Json.Num(position)) ++
      mask.toVector.map(names => "m" -> obj(names.map(_ -> Json.True))))

  private def ownedChildrenOf(c: CollectionMapping, snap: Option[ValueSnapshot]): Vector[ValueSnapshot] =
    snap match
      case None => Vector.empty
      case Some(s) =>
        s.owned.get(c.name).getOrElse {
          s.deferredOwned.get(c.name) match
            case Some((cm, ref: Deferred[?] @unchecked)) =>
              val elems = ref.get.asInstanceOf[Vector[Any]]
              val ids = mutable.HashSet.empty[UUID]
              val built = ValueSnapshot.snapshotElements(cm, elems, validate = false)
              built.foreach { v =>
                if !ids.add(v.id) then throw IllegalArgumentException(s"${cm.path}: ${v.id} occurs twice in the aggregate")
              }
              built
            case _ => Vector.empty
        }

  private def walk(mapping: EntityMapping, old: Option[ValueSnapshot], current: ValueSnapshot): Unit =
    for c <- mapping.collections do
      val unchangedDeferred = !inserting && c.deferred && (for
        o <- old
        (_, oldRef) <- o.deferredOwned.get(c.name)
        (_, nowRef) <- current.deferredOwned.get(c.name)
      yield oldRef eq nowRef).contains(true)

      if !unchangedDeferred then
        val k = tree.indexWhere(_ eq c)
        val previous = ownedChildrenOf(c, old)
        val next = ownedChildrenOf(c, Some(current))
        val oldById = previous.zipWithIndex.map((v, i) => v.id -> (v, i)).toMap
        val nextIds = next.map(_.id).toSet
        previous.filterNot(v => nextIds(v.id)).foreach { v =>
          deletedIds(k) += v.id
          deletes(k) += obj(Vector(c.element.id.column -> Json.Str(v.id.toString), "__owner" -> Json.Str(current.id.toString)))
        }
        next.zipWithIndex.foreach { (v, i) =>
          oldById.get(v.id) match
            case Some((prior, position)) =>
              val changed = changes(c.element, prior, v) ++ (if position != i then Vector("position") else Vector.empty)
              if changed.nonEmpty then updates(k) += childRow(c, current.id, v, i, Some(changed))
              walk(c.element, Some(prior), v)
            case None =>
              insertedIds(k) += v.id
              inserts(k) += childRow(c, current.id, v, i, None)
              walk(c.element, None, v)
        }

  walk(statements.root, before, after)
  for k <- tree.indices if deletedIds(k).exists(insertedIds(k)) do
    throw IllegalArgumentException(s"${tree(k).path}: an owned value cannot move between owners in one save")

  private val changed = before.fold(Vector.empty[String])(changes(statements.root, _, after))

  def isEmpty: Boolean = !inserting && changed.isEmpty && tree.indices.forall(k => deletes(k).isEmpty && updates(k).isEmpty && inserts(k).isEmpty)

  def parameters: Vector[String] =
    val current = row(statements.root, after, changed.toSet, isInsert = inserting)
    val root = if inserting then obj(current) else obj(current ++ Vector("expected" -> Json.Num(after.version.get), "m" -> obj(changed.map(_ -> Json.True))))
    val result = Vector.newBuilder[String]
    result += Json.Arr(Vector(root)).render
    tree.indices.foreach { k =>
      if !inserting then
        result += Json.Arr(deletes(k).toVector).render
        result += Json.Arr(updates(k).toVector).render
      result += Json.Arr(inserts(k).toVector).render
    }
    result.result()
