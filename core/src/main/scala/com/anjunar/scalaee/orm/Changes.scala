package com.anjunar.scalaee.orm

import java.util.UUID

import com.anjunar.scalaee.json.Json

/** What a save did to one entity (4.3, P1-F6). */
enum ChangeKind:
  case Inserted, Updated, Deleted

/** One property's values before and after, in the ORM's JSON form (`Json.Null` for none). A list element's move is the
  * pseudo-property `position`.
  */
final case class PropertyChange(property: String, before: Json, after: Json)

/** One entity a save inserted, changed or deleted (4.3): its type, id and place (`Order` for a root, `Order.lines` for an
  * element), its root, the instance where it is still in memory (not for a deleted element), and the properties that
  * changed. A deleted element's own elements go with it (`ON DELETE CASCADE`) and are not listed. Domain events, an
  * audit trail or an outbox row are built from these, not from listeners.
  */
final case class EntityChange(
    kind: ChangeKind,
    entityType: String,
    id: UUID,
    path: String,
    root: Root,
    entity: Option[Entity],
    properties: Vector[PropertyChange]
):
  override def toString: String =
    s"$kind $path $id" + (if properties.isEmpty then "" else properties.map(p => s"${p.property}: ${p.before.render} -> ${p.after.render}").mkString(" (", ", ", ")"))

/** Hears of every save of a session of its database (8.4): after the statement returned, or inside a transaction after
  * its commit, never after a rollback. The CDI module fires the changes as events from here. Called on the session's
  * thread; what it throws reaches the caller of `save` or `transaction`, after the write.
  */
trait SaveObserver:
  def saved(session: Session, changes: Vector[EntityChange]): Unit
