package com.anjunar.scalaee.orm

import scala.concurrent.duration.FiniteDuration

// Transactions with options (1.1, WP10; docs/uow/design.md 2): propagation, read-only, a time-out, the isolation level.

/** How a `transaction` call relates to one that is running (design 2.1). */
enum Propagation:
  /** Join a running transaction, or begin one: the behaviour of 1.0. */
  case Required
  /** Always a new transaction, in a new session of the same database and scope (design 2.2). */
  case RequiresNew
  /** Join; without a running transaction an `IllegalStateException`. */
  case Mandatory

/** The isolation level; on SQLite every transaction is serialisable, which meets each of them (design 2.3). */
enum Isolation:
  case ReadCommitted, RepeatableRead, Serializable

/** What a `transaction` asks for (design 2.1). `isolation = None`: the database's default. Joining a running
  * transaction checks the options against it: a read-write call inside a read-only transaction and another isolation
  * level are refused, a shorter time-out tightens the deadline.
  */
final case class TransactionOptions(
    propagation: Propagation = Propagation.Required,
    readOnly: Boolean = false,
    timeout: Option[FiniteDuration] = None,
    isolation: Option[Isolation] = None
)

/** How a transaction ended, for `afterCompletion` (design 2.4). `Unknown`: the connection broke while `COMMIT` was in
  * flight (`CommitUnknown`).
  */
enum Outcome:
  case Committed, RolledBack, Unknown
