package com.anjunar.scalaee.orm

import java.util.UUID

import com.anjunar.scalaee.reflection.annotation.reflect

/** A reference to another aggregate's root (3.2): an immutable value, never a proxy. Three cases: empty (a NULL
  * foreign key), an id, an id with its target at hand. The cases are unequal as values; two references with the same
  * id in the same case are equal.
  *
  * `get` loads the target on first access through the session that read the reference, with the target class's
  * `@BatchSize` (4.2, Q-O14). A reference made by hand from an id (`Ref(id)`) is bound to no session; its `get` fails
  * with `NotLoaded` until a session read it.
  */
@reflect
sealed trait Ref[T]:
  /** The target's id: a stored value, so that a policy's owner path reads it without loading (Property Policy 5.8, XR-PP2). */
  val id: Option[UUID]
  def isEmpty: Boolean = id.isEmpty
  def isLoaded: Boolean

  /** The target; `NotLoaded` for an empty reference or one no open session can load. */
  def get: T

object Ref:
  private object EmptyRef extends Ref[Nothing]:
    val id: Option[UUID]   = None
    def isLoaded: Boolean  = false
    def get: Nothing       = throw new NotLoaded("Ref.empty", "an empty reference has no target")
    override def toString  = "Ref.empty"

  /** A target known by its key. `loader` is the session that read it (not part of the value). */
  private[orm] final class ById[T](key: UUID, loader: Option[UUID => T]) extends Ref[T]:
    val id: Option[UUID]  = Some(key)
    def isLoaded: Boolean = false
    def get: T = loader match
      case Some(load) => load(key)
      case None       => throw new NotLoaded(s"Ref($key)", "made from an id; no session read it")
    override def equals(other: Any): Boolean = other match
      case r: ById[?] => r.id == id
      case _          => false
    override def hashCode: Int    = key.hashCode * 31 + 1
    override def toString: String = s"Ref($key)"

  /** A target at hand. */
  private[orm] final class Loaded[T](key: UUID, target: T) extends Ref[T]:
    val id: Option[UUID]  = Some(key)
    def isLoaded: Boolean = true
    def get: T            = target
    override def equals(other: Any): Boolean = other match
      case r: Loaded[?] => r.id == id
      case _            => false
    override def hashCode: Int    = key.hashCode * 31 + 2
    override def toString: String = s"Ref.of($key)"

  def empty[T]: Ref[T] = EmptyRef.asInstanceOf[Ref[T]]

  def apply[T](id: UUID): Ref[T] = new ById[T](id, None)

  def of[T <: Root](target: T): Ref[T] = new Loaded[T](target.id.get, target)

  /** A loaded reference to a value aggregate with its key and target at hand. */
  def loaded[T](id: UUID, target: T): Ref[T] = new Loaded[T](id, target)

  /** A reference a session read: `get` loads through `load`. For the ORM's core. */
  def bound[T](id: UUID, load: UUID => T): Ref[T] = new ById[T](id, Some(load))
