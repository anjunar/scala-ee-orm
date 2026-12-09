package com.anjunar.scalaee.orm.spi

import java.util.concurrent.atomic.AtomicReference

/** Wraps a wait of a connection source that suspends the running turn (1.1, WP5, P4-F1): on Node.js linked to
  * WebAssembly with JSPI every statement waits for the driver's promise, and other turns, other requests, run until it
  * resumes (10.1). State a web stack binds to "the thread" for the running request (CDI's contexts) must be unbound
  * while the turn waits and bound again after; a web integration registers an interceptor that does so, as
  * `scala-ee-orm-servlet` does for Servlet's `Suspension` (Servlet 7.4).
  */
trait WaitInterceptor:
  def around[T](waiting: () => T): T

/** The interceptors of the process. On the JVM nothing suspends: a statement blocks, and the interceptors are never
  * called.
  */
object Waits:
  private val interceptors = new AtomicReference[List[WaitInterceptor]](Nil)

  /** Adds `interceptor` once: one already there is not added again. */
  def add(interceptor: WaitInterceptor): Unit =
    interceptors.updateAndGet(l => if l.exists(_ eq interceptor) then l else l :+ interceptor)
    ()

  def remove(interceptor: WaitInterceptor): Unit =
    interceptors.updateAndGet(l => l.filterNot(_ eq interceptor))
    ()

  /** Runs one wait inside the interceptors, the first added outermost. For connection sources that suspend. */
  def run[T](waiting: () => T): T =
    interceptors.get match
      case Nil => waiting()
      case all => all.foldRight(waiting)((i, inner) => () => i.around(inner))()