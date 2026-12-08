package com.anjunar.scalaee.orm.servlet

import com.anjunar.scalaee.orm.{Database, Session}
import com.anjunar.scalaee.servlet.{AsyncEvent, AsyncListener, Filter, FilterChain, ServletRequest, ServletResponse}

/** A unit of work per request (8.3, Servlet XR-S7 and 12.6): a session opened before the chain and closed after the
  * request, on the request's own execution, so that a blocking servlet on the JVM and a direct-style one on Node.js use
  * it alike. With `transactional` the synchronous part of the chain runs in one transaction of it (4.5), committed when
  * the chain returns and rolled back when it throws.
  *
  * A request that went asynchronous keeps its session until the asynchronous context completes; a transaction never
  * spans the asynchronous part. A dispatch inside the request (forward, include, an asynchronous dispatch) finds the
  * session that is there. Map the filter with `setAsyncSupported(true)` where servlets go asynchronous.
  */
final class OrmFilter(database: Database, transactional: Boolean = false) extends Filter:

  def doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain): Unit =
    request.getAttribute(OrmRequest.Attribute) match
      case Some(_: Session) => chain.doFilter(request, response)
      case _ =>
        val session = database.openSession()
        request.setAttribute(OrmRequest.Attribute, session)
        var async = false
        try
          if transactional then session.transaction(chain.doFilter(request, response))
          else chain.doFilter(request, response)
          async = request.isAsyncStarted
          if async then
            request.asyncContext.addListener(new AsyncListener:
              override def onComplete(event: AsyncEvent): Unit = OrmFilter.end(session)
            )
        finally if !async then OrmFilter.end(session)

object OrmFilter:
  /** Closing writes nothing (4.1); afterwards an unloaded collection fails with `NotLoaded`. */
  private def end(session: Session): Unit = session.close()

/** The request's session, as [[OrmFilter]] set it. */
object OrmRequest:
  /** The request attribute that holds it. */
  final val Attribute = "com.anjunar.scalaee.orm.session"

  def session(request: ServletRequest): Session = request.getAttribute(Attribute) match
    case Some(s: Session) => s
    case _                => throw new IllegalStateException("no ORM session on this request: map OrmFilter in front of it (8.3)")
