package com.anjunar.scalaee.orm.core

import scala.concurrent.duration.FiniteDuration
import scala.scalajs.js

/** Work that belongs to no caller, for live queries (docs/ARCHITECTURE.md 8.5): on JavaScript a task of the event loop,
  * whose timer keeps no Node.js process alive.
  */
private[orm] object Background:
  def after(delay: FiniteDuration)(task: () => Unit): Unit =
    val timer = js.timers.setTimeout(delay.toMillis.toDouble)(task()).asInstanceOf[js.Dynamic]
    if js.typeOf(timer) == "object" && js.typeOf(timer.unref) == "function" then timer.unref(): Unit
