package com.anjunar.scalaee.orm

import java.util.UUID

/** The ORM's errors (4.6). A database error is the cause where there is one. */
sealed abstract class OrmException(message: String, cause: Throwable) extends RuntimeException(s"[scala-ee-orm] $message", cause)

/** `get` found no row. */
final class NotFound(val entity: String, val id: UUID) extends OrmException(s"$entity $id does not exist", null)

/** An access to what is not loaded, where it cannot load: after the session closed, or on a reference that no session
  * read (4.2). `path` names the member, as Hibernate's `LazyInitializationException` does.
  */
final class NotLoaded(val path: String, reason: String) extends OrmException(s"$path is not loaded: $reason", null)

/** The version in the database is not the one expected (4.3), or the root changed between two load steps (4.2). */
final class StaleAggregate(val entity: String, val id: UUID, val expected: Long, detail: String)
    extends OrmException(s"$entity $id is not at version $expected: $detail", null)

/** The children in the database are not what the snapshot said although the root version matched: the save's
  * assertion failed (5.4), and the whole statement was undone.
  */
final class AggregateDamaged(val entity: String, val id: Option[UUID], cause: Throwable)
    extends OrmException(s"$entity${id.fold("")(i => s" $i")}: the rows in the database do not match the snapshot; nothing was written", cause)

/** A load would have to wait inside `Property.batch` or a listener, where it must not (4.2, Q-O13). */
final class LoadInBatch(val path: String)
    extends OrmException(s"$path would load inside Property.batch or a listener; load it before (Session.load, or a read before the batch)", null)

/** A delete stopped by a reference from another aggregate (4.4). */
final class StillReferenced(val constraint: String, cause: Throwable)
    extends OrmException(s"still referenced ($constraint)", cause)

/** A unique constraint refused the write (4.6). */
final class UniqueViolation(val constraint: String, cause: Throwable) extends OrmException(s"unique constraint $constraint", cause)

/** A locking load or query met a row another transaction holds, with `LockWait.NoWait` or past `LockWait.Timeout` (1.1,
  * WP15). The statement failed, so the transaction is rollback-only: retry in a new one.
  */
final class LockNotAvailable(val entity: String, cause: Throwable)
    extends OrmException(s"$entity: a row is locked by another transaction; the transaction cannot go on", cause)

/** One reason an aggregate may not be saved (1.1, WP19): the member's path from the root (`emails[2].value`) and why. */
final case class Violation(path: String, message: String)

/** The aggregate breaks a rule of its mapping (4.6; 1.1, WP19, A-O11), found before any SQL: a [[Required]] member is
  * empty. Nothing was written. A `Validator` (8.3) may throw it too; Scala EE Validation throws its own
  * `ConstraintViolationException`.
  */
final class ValidationFailed(val entity: String, val id: UUID, val violations: Vector[Violation])
    extends OrmException(s"$entity $id: ${violations.map(v => s"${v.path} ${v.message}").mkString("; ")}", null)
/** The connection broke while `COMMIT` was in flight: the outcome is unknown (4.5). */
final class CommitUnknown(cause: Throwable) extends OrmException("the commit's outcome is unknown", cause)

/** A transaction ran past its `timeout` (1.1, WP10; docs/uow/design.md 2.3): checked before each statement and before
  * `COMMIT`, on every runtime; the transaction was rolled back.
  */
final class TransactionTimedOut(val timeout: scala.concurrent.duration.FiniteDuration)
    extends OrmException(s"the transaction ran past its time-out of $timeout; it was rolled back", null)

/** Any other database error, with the database's own code: PostgreSQL's SQLSTATE; a dialect's code for another
  * database (Q-O16), so a value of `sqlState` is bound to the database by nature.
  */
final class DatabaseError(val sqlState: String, message: String, cause: Throwable) extends OrmException(s"$sqlState: $message", cause)

/** The mapping of a class is not valid (3, 9): reported before any SQL. */
final class MappingException(message: String) extends OrmException(message, null)

/** A document meant to change a root carried no version, or none that can be read, where the caller requires one
  * (1.1, WP21, F-OV1): a client must send the version it read, so that a stale change is refused.
  */
final class VersionRequired(val entity: String, val id: UUID, detail: String)
    extends OrmException(s"$entity $id: the document carries no version: $detail", null)
