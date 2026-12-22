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
  /** The major version of the PostgreSQL server (1.2), for the few statements that depend on it. A source that knows it
    * without a statement overrides this one, which asks; a database without a server is never asked.
    */
  def serverVersion: Int = PostgresVersion.major(query("show server_version_num", Nil).head.nn)
  /** Back to the source; `broken` discards it. Called exactly once. */
  def release(broken: Boolean): Unit

/** The versions of PostgreSQL the ORM runs on (11). The sources check a new connection's server, so that an older one is
  * refused by name when the application starts, not by a missing function at its first save.
  */
object PostgresVersion:
  /** The oldest supported major version: the suites run on each one from here to 19. */
  final val Minimum = 15

  /** The major version of `server_version_num`: 15 of `150020`. */
  def major(number: String): Int = number.toInt / 10000

  /** Refuses a server older than [[Minimum]] with SQLSTATE 0A000 (`feature_not_supported`). */
  def check(major: Int): Unit =
    if major < Minimum then
      throw new SqlFailure("0A000", None, s"Scala EE ORM needs PostgreSQL $Minimum or later; this server is PostgreSQL $major", null)

/** A database error as the driver reported it. `lostDuringCommit`: the connection broke while `COMMIT` was in flight. */
final class SqlFailure(
    val sqlState: String,
    val constraint: Option[String],
    message: String,
    cause: Throwable,
    val lostDuringCommit: Boolean = false
) extends RuntimeException(message, cause)
