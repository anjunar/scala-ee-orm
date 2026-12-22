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

  /** What the interceptor stands for, where several modules register one for the same thing (`Waits.ServletSuspension`
    * from both `scala-ee-orm-servlet` and `scala-ee-orm-rs`): [[Waits.add]] keeps one interceptor per key. Empty: the
    * interceptor stands for itself.
    */
  def key: String = ""

/** The interceptors of the process. On the JVM nothing suspends: a statement blocks, and the interceptors are never
  * called.
  */
object Waits:
  private val interceptors = new AtomicReference[List[WaitInterceptor]](Nil)

  /** The key of an interceptor that runs a wait as one of Servlet's suspensions (`Suspension.run`, Servlet 7.4). */
  final val ServletSuspension = "com.anjunar.scalaee.http.spi.Suspension"

  private def same(a: WaitInterceptor, b: WaitInterceptor): Boolean = (a eq b) || (a.key.nonEmpty && a.key == b.key)

  /** Adds `interceptor` once: one already there, or one of the same non-empty key, is kept and this one is not added.
    * So the servlet filter, the REST provider and an application may all register Servlet's suspension; a wait runs
    * inside it once. A custom setup (another web integration) registers its own interceptor here.
    */
  def add(interceptor: WaitInterceptor): Unit =
    interceptors.updateAndGet(l => if l.exists(same(_, interceptor)) then l else l :+ interceptor)
    ()

  /** Removes `interceptor`, or the one of its non-empty key. */
  def remove(interceptor: WaitInterceptor): Unit =
    interceptors.updateAndGet(l => l.filterNot(same(_, interceptor)))
    ()

  /** How many interceptors are registered. */
  def size: Int = interceptors.get.size

  private val starter = new AtomicReference[(() => Unit) => Unit](task => task())

  /** How work begins that belongs to no request, such as a live query's run (1.2, 8.5), where a wait suspends the
    * running turn: a source that waits so says it when it is made, with `task => js.async(task())`. Elsewhere the work
    * simply runs, on the JVM on a virtual thread of its own.
    */
  def startWith(start: (() => Unit) => Unit): Unit = starter.set(start)

  /** Runs `task` as `startWith` says. */
  private[orm] def start(task: () => Unit): Unit = starter.get()(task)

  /** Runs one wait inside the interceptors, the first added outermost. For connection sources that suspend. */
  def run[T](waiting: () => T): T =
    interceptors.get match
      case Nil => waiting()
      case all => all.foldRight(waiting)((i, inner) => () => i.around(inner))()