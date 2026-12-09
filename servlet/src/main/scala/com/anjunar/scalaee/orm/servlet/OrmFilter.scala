package com.anjunar.scalaee.orm.servlet

import com.anjunar.scalaee.http.spi.Suspension
import com.anjunar.scalaee.orm.{Database, Session, SessionScope, UnitOfWork, WorkMode}
import com.anjunar.scalaee.orm.spi.{WaitInterceptor, Waits}
import com.anjunar.scalaee.servlet.{AsyncEvent, AsyncListener, Filter, FilterChain, ServletRequest, ServletResponse}
import com.anjunar.scalaee.servlet.http.{HttpServletRequest, HttpServletResponse}

/** A unit of work per request (8.3, Servlet XR-S7 and 12.6): a session opened before the chain and closed after the
  * request, on the request's own execution, so that a blocking servlet on the JVM and a direct-style one on Node.js use
  * it alike. With `transactional` the synchronous part of the chain runs in one transaction of it (4.5), committed when
  * the chain returns and rolled back when it throws.
  *
  * A request that went asynchronous keeps its session until the asynchronous context completes; a transaction never
  * spans the asynchronous part. A dispatch inside the request (forward, include, an asynchronous dispatch) finds the
  * session that is there. Map the filter with `setAsyncSupported(true)` where servlets go asynchronous.
  *
  * 1.1 (docs/uow/design.md 3, 4): `OrmFilter(database, scopeOf, modeOf)` opens a [[UnitOfWork]] in the request's
  * scope and mode, by default by the HTTP method: a GET reads in a read-only session, a write commits when the chain
  * returned with a status below 400 and rolls back otherwise. The filter cannot see the status before the body is
  * written, so it commits after the chain; `scala-ee-orm-rs` commits before the body. Since 1.1 a filter registers
  * [[OrmFilter.suspension]] with `spi.Waits` (P4-F1).
  */
final class OrmFilter private (database: Database, transactional: Boolean,
                               units: Option[(ServletRequest => SessionScope, ServletRequest => WorkMode)]) extends Filter:
  Waits.add(OrmFilter.suspension)

  /** The filter of 1.0: a read-write session without a scope, `transactional` as above. */
  def this(database: Database, transactional: Boolean = false) = this(database, transactional, None)

  def doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain): Unit =
    request.getAttribute(OrmRequest.Attribute) match
      case Some(_: Session) => chain.doFilter(request, response)
      case _ =>
        units match
          case None                   => plain(request, response, chain)
          case Some((scopeOf, modeOf)) => unit(request, response, chain, new UnitOfWork(database, scopeOf(request), modeOf(request)))

  private def plain(request: ServletRequest, response: ServletResponse, chain: FilterChain): Unit =
    val session = database.openSession()
    request.setAttribute(OrmRequest.Attribute, session)
    var async = false
    try
      if transactional then session.transaction(chain.doFilter(request, response))
      else chain.doFilter(request, response)
      async = request.isAsyncStarted
      if async then
        request.asyncContext.addListener(new AsyncListener:
          override def onComplete(event: AsyncEvent): Unit = session.close()
        )
    finally if !async then session.close()

  private def unit(request: ServletRequest, response: ServletResponse, chain: FilterChain, unit: UnitOfWork): Unit =
    request.setAttribute(OrmRequest.Attribute, unit.session)
    request.setAttribute(OrmRequest.UnitAttribute, unit)
    var async = false
    try
      try chain.doFilter(request, response)
      catch
        case t: Throwable =>
          try unit.beforeBody(failed = true)
          catch case u: Throwable => if !(u eq t) then t.addSuppressed(u)
          throw t
      unit.beforeBody(failed = OrmFilter.status(response) >= 400)
      async = request.isAsyncStarted
      if async then
        request.asyncContext.addListener(new AsyncListener:
          override def onComplete(event: AsyncEvent): Unit = unit.end()
        )
    finally if !async then unit.end()

object OrmFilter:
  /** A wait for the database is one of Servlet's suspensions (1.1, WP5, P4-F1): on Node.js under direct style the
    * interceptors of `Suspension` run around it, CDI's integration unbinding the request's contexts while it waits.
    * Every filter registers it; an integration without the filter registers it with `Waits.add`.
    */
  val suspension: WaitInterceptor = new WaitInterceptor:
    def around[T](waiting: () => T): T = Suspension.run(waiting)
    override def key: String           = Waits.ServletSuspension

  /** A filter of units of work (design 4): each request's scope from `scopeOf`, its mode from `modeOf`. */
  def apply(database: Database, scopeOf: ServletRequest => SessionScope,
            modeOf: ServletRequest => WorkMode = byMethod): OrmFilter =
    new OrmFilter(database, false, Some((scopeOf, modeOf)))

  /** The mode by the HTTP method ([[WorkMode.byMethod]]); a request that is not HTTP writes. */
  def byMethod(request: ServletRequest): WorkMode = request match
    case h: HttpServletRequest => WorkMode.byMethod(h.method)
    case _                     => WorkMode.Write()

  private def status(response: ServletResponse): Int = response match
    case h: HttpServletResponse => h.status
    case _                      => 200

/** The request's session, as [[OrmFilter]] set it. */
object OrmRequest:
  /** The request attribute that holds it. */
  final val Attribute = "com.anjunar.scalaee.orm.session"

  /** The request attribute that holds the [[UnitOfWork]], where a unit filter opened one (1.1). */
  final val UnitAttribute = "com.anjunar.scalaee.orm.unit"

  def session(request: ServletRequest): Session = request.getAttribute(Attribute) match
    case Some(s: Session) => s
    case _                => throw new IllegalStateException("no ORM session on this request: map OrmFilter in front of it (8.3)")

  /** The request's unit of work, if a unit filter opened one (1.1). */
  def unit(request: ServletRequest): Option[UnitOfWork] = request.getAttribute(UnitAttribute) match
    case Some(u: UnitOfWork) => Some(u)
    case _                   => None
