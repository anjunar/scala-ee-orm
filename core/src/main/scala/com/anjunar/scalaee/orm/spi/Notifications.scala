package com.anjunar.scalaee.orm.spi

/** PostgreSQL's `LISTEN` (1.2, docs/ARCHITECTURE.md 8.5.3): a connection source that can also hear what it did not ask
  * for, `JdbcSource` on the JVM and `NodePgSource` on Node.js. `ChangeRelay` uses it.
  */
trait Notifications:
  /** Listens on `channel` with a connection of its own until the answer is closed. A lost connection is opened again
    * after a second, then after two, up to half a minute. Returns at once; `listener` is called from elsewhere, one call
    * after the other, and must not wait.
    */
  def listen(channel: String, listener: NotificationListener): AutoCloseable

trait NotificationListener:
  /** Now it listens, for the first time or again: what was sent before went unheard. */
  def began(): Unit
  def heard(payload: String): Unit
  /** The connection broke or did not come about; it is tried again. */
  def lost(failure: Throwable): Unit
