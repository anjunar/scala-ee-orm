package com.anjunar.scalaee.orm.spi

/** Where a session's statements go (10.1): one implementation per driver, pgJDBC on the JVM (`scala-ee-orm-jdbc`),
  * node-postgres on Node.js under JSPI (phase 4). Every call returns its result: on the JVM by blocking a (virtual)
  * thread, on Node.js by suspending. The core never waits itself.
  */
trait ConnectionSource:
  /** A connection for one statement, or for a transaction from `BEGIN` to its end (4.1). */
  def lease(): DbConnection
  def close(): Unit = ()
  /** Whether every lease is the same connection (a browser worker's): then no second transaction can begin beside a running
    * one (1.1, docs/uow/design.md 7).
    */
  def singleConnection: Boolean = false

trait DbConnection:
  /** Runs `sql` with text parameters and returns the first column of every row as text (NULL as `null`). A database
    * error is a [[SqlFailure]].
    */
  def query(sql: String, parameters: Seq[String]): Vector[String | Null]
  def begin(): Unit
  /** `BEGIN` for a read-only transaction (1.1, docs/uow/design.md 2.3); a source that begins differently for one (SQLite's
    * `BEGIN DEFERRED`, no write lock) overrides it.
    */
  def beginReadOnly(): Unit = begin()
  def commit(): Unit
  def rollback(): Unit
  /** Back to the source; `broken` discards it. Called exactly once. */
  def release(broken: Boolean): Unit

/** A database error as the driver reported it. `lostDuringCommit`: the connection broke while `COMMIT` was in flight. */
final class SqlFailure(
    val sqlState: String,
    val constraint: Option[String],
    message: String,
    cause: Throwable,
    val lostDuringCommit: Boolean = false
) extends RuntimeException(message, cause)
