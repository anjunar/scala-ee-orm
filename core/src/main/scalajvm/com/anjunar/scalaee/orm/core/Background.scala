package com.anjunar.scalaee.orm.core

import scala.concurrent.duration.FiniteDuration

/** Work that belongs to no caller, for live queries (docs/ARCHITECTURE.md 8.5): on the JVM a virtual thread, which keeps
  * no process alive and inherits nothing from the thread that asked for it.
  */
private[orm] object Background:
  def after(delay: FiniteDuration)(task: () => Unit): Unit =
    Thread.ofVirtual().name("scala-ee-orm-live").inheritInheritableThreadLocals(false).start { () =>
      if delay.toNanos > 0 then Thread.sleep(delay.toMillis, (delay.toNanos % 1000000L).toInt)
      task()
    }: Unit
