package com.anjunar.scalaee.orm

import scala.concurrent.duration.FiniteDuration

/** How a locking load or query meets a root row that another transaction holds (1.1, WP15; docs/ARCHITECTURE.md 4.5).
  * A lock is on the root row only (`FOR NO KEY UPDATE OF r` on PostgreSQL); the aggregate's other tables are not locked:
  * every save of the aggregate updates the root row, so the root's lock serialises its writers, and the version guards
  * the rest. Only in a transaction that may write.
  *
  *   - `Wait`: until the other transaction ends (or the transaction's time-out).
  *   - `NoWait`: `LockNotAvailable` at once.
  *   - `SkipLocked`: such rows are left out of the result, as by a queue's workers (`find` answers `None`).
  *   - `Timeout(limit)`: waits at most `limit`, then `LockNotAvailable`.
  *
  * SQLite has no row locks: a transaction that may write holds the database's write lock from its start (`BEGIN
  * IMMEDIATE`), so no other writer holds any row; every mode answers the rows the query matches, and the waiting is at
  * the transaction's start (the source's busy time-out).
  */
enum LockWait:
  case Wait
  case NoWait
  case SkipLocked
  case Timeout(limit: FiniteDuration)