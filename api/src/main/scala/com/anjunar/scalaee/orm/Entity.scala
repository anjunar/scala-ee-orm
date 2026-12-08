package com.anjunar.scalaee.orm

import java.util.UUID

import com.anjunar.scalaee.property.Property
import com.anjunar.scalaee.reflection.annotation.reflect

/** An entity: a class of properties with an identity (docs/ARCHITECTURE.md 3.1, 3.3). The id is a UUID version 7,
  * assigned when the object is constructed, so that a graph has its keys before it is saved. `@reflect` is inherited:
  * every entity class is described by Reflection's plugin, under `ReflectionScope.Annotated` too.
  *
  * An entity that is not a [[Root]] is owned: it lives in a collection of its owner and dies with it.
  */
@reflect
trait Entity:
  val id: Property[UUID] = Property(Uuid7.next())

  /** The snapshot of what was last read from or written to the database, in a slot the mapper owns (3.3); `null` for
    * a new entity. Not a member Reflection describes (qualified private).
    */
  private[orm] var ormSnapshot: AnyRef | Null = null

/** The root of an aggregate (3.1): the unit of loading, saving, deleting and of the version check. `version` is the
  * expected version of the next save; -1 means never saved (3.3).
  */
@reflect
trait Root extends Entity:
  val version: Property[Long] = Property(-1L)
