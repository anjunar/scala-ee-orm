package com.anjunar.scalaee.orm

import com.anjunar.scalaee.reflection.annotation.reflect

/** A large value that does not travel with its row (3.4; 1.1, WP12b): a medium's bytes, a long text. Explicit like
  * [[Ref]]: a member `Property[Deferred[T]]` (or `Property[Option[Deferred[T]]]`) keeps a column of `T`'s type that no
  * load and no query selects. Two cases:
  *
  *   - read: the session that loaded the row hands out a value whose `get` reads the column on first access (one
  *     statement) and keeps it; `NotLoaded` after that session closed. A save never writes it and never sees a change
  *     in it, whether or not it was read.
  *   - at hand: `Deferred.of(value)` sets a new value; the next save writes it.
  *
  * A deferred value is compared by identity, not by content: setting `Deferred.of(x)` is a change even where `x` is the
  * stored value. Two values are equal only where they are the same instance.
  */
@reflect
sealed trait Deferred[T]:
  /** Whether the value is in memory: set by the application, or read once. Does not read. */
  def isLoaded: Boolean

  /** The value; the first access of a stored one reads it through the session that loaded its row. */
  def get: T

object Deferred:
  /** A new value, written by the next save. */
  def of[T](value: T): Deferred[T] = new AtHand[T](value)

  /** A stored value `load` reads on first access (for the ORM's core). `what` names it in a failure. */
  def stored[T](what: String, load: () => T): Deferred[T] = new Stored[T](what, load)

  private final class AtHand[T](value: T) extends Deferred[T]:
    def isLoaded: Boolean = true
    def get: T            = value
    override def toString = "Deferred.of(…)"

  private final class Stored[T](what: String, load: () => T) extends Deferred[T]:
    private var read: Boolean = false
    private var value: T      = null.asInstanceOf[T]
    def isLoaded: Boolean = read
    def get: T =
      if !read then
        value = load()
        read = true
      value
    override def toString = s"Deferred($what${if read then ", read" else ""})"