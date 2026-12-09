package com.anjunar.scalaee.orm.rs

import scala.annotation.StaticAnnotation

import com.anjunar.scalaee.annotation.Priority
import com.anjunar.scalaee.http.spi.Suspension
import com.anjunar.scalaee.orm.spi.{WaitInterceptor, Waits}
import com.anjunar.scalaee.orm.{Database, Session, SessionScope, SessionScopes, StaleAggregate, UnitOfWork, VersionRequired, WorkMode}
import com.anjunar.scalaee.orm.cdi.{ReadOnly, Transactional, TransactionalInterceptor}
import com.anjunar.scalaee.reflection.{Annotation, SymbolId, Type}
import com.anjunar.scalaee.reflection.annotation.reflect
import com.anjunar.scalaee.rs.container.{ContainerRequestContext, ContainerRequestFilter, ContainerResponseContext, RequestCompletion, ResourceInfo}
import com.anjunar.scalaee.rs.core.Response
import com.anjunar.scalaee.rs.ext.{BindingContext, ExceptionMapper, ParameterBinder, Provider}

/** On a resource method or its class: a GET (or any read) runs in one read-only transaction, so that every read of the
  * request sees one snapshot (docs/uow/design.md 4). The isolation is `RepeatableRead`, or the one `@IsolationLevel`
  * names.
  */
@reflect final class ConsistentRead extends StaticAnnotation

/** The unit of work of a REST request (docs/uow/design.md 5, JAX-RS A-RS2): a request filter and a
  * `RequestCompletion` in one provider.
  *
  *  - The request filter, after matching, opens a [[UnitOfWork]] in the request's scope and mode and keeps it in the
  *    request's property [[OrmRest.UnitProperty]]. The mode is the HTTP method's ([[WorkMode.byMethod]]), unless the
  *    resource method, else its class, says otherwise: `@Transactional` (the CDI module's) makes any method a write,
  *    with the options `@RequiresNew`, `@ReadOnly`, `@TransactionTimeout` and `@IsolationLevel` beside it; `@ReadOnly`
  *    alone makes a POST a read; [[ConsistentRead]] gives a read a transaction.
  *  - `beforeWrite`, after the response filters and before the status and the headers go out, commits a write, or
  *    rolls it back where the status is 400 or more. A commit that fails is thrown from there, and JAX-RS answers it as
  *    an exception of the resource method (a mapped status, else a 500 without an entity): never a 200 whose changes
  *    were lost. It runs once per unit; JAX-RS calls it again for the error's response, and then it does nothing.
  *  - `afterCompletion`, once per request, after the body or after writing it failed, ends the unit: a read's
  *    transaction is rolled back, a write whose `beforeWrite` never ran (the response failed before) is rolled back,
  *    and the session is closed. Lazy loads while the body is written still run through the session.
  *
  * The provider takes no body: it does not carry `@ReadsEntity`. Register one instance, which runs before
  * authentication (priority 500), so that the filters after it use the request's session:
  *
  * {{{
  * RestApplication.builder
  *   .register(OrmUnitOfWork(db, request => SessionScope(locale = request.getHeaderString("Accept-Language"))))
  *   .register(new OrmSessionBinder)    // `session: Session` as a resource method's parameter
  * }}}
  *
  * Behind the servlet filter of `scala-ee-orm-servlet` (`OrmFilter(database, scopeOf)`, mapped in front of the REST
  * servlet), the request already has a unit: a request's properties are the servlet request's attributes there (JAX-RS
  * 1.1, F-ORS-1), so the provider finds it and joins it. The filter opened it, so the filter commits and ends it; the
  * provider neither commits nor ends a unit it did not open. A resource method that asks for more than the open unit
  * gives (a write in a read, a consistent read without the same isolation, a writable transaction in a read-only one,
  * another isolation level) is refused with an `IllegalStateException` before it runs, never quietly downgraded; the
  * open unit's time-out stays. See [[OrmRest.refusal]].
  *
  * Since 1.1 the provider registers [[OrmRest.suspension]] with `spi.Waits` (WP5): on Node.js linked to WebAssembly
  * with JSPI a wait for the database is one of Servlet's suspensions, so CDI's request context is unbound while the
  * request waits and bound again after. The servlet filter registers the same key; it runs once.
  */
@reflect @Priority(OrmRest.Priority)
final class OrmUnitOfWork private (database: Database, scopeOf: ContainerRequestContext => SessionScope,
                                   modeOf: ContainerRequestContext => WorkMode) extends ContainerRequestFilter, RequestCompletion:

  /** Each request's scope from `scopes` (design 3), its mode by [[OrmRest.modeOf]]. */
  def this(database: Database, scopes: SessionScopes) = this(database, _ => scopes.current, OrmRest.modeOf)

  Waits.add(OrmRest.suspension)

  def filter(requestContext: ContainerRequestContext): Unit =
    OrmRest.unit(requestContext) match
      case None =>
        val unit = new UnitOfWork(database, scopeOf(requestContext), modeOf(requestContext))
        requestContext.setProperty(OrmRest.UnitProperty, unit)
        requestContext.setProperty(OrmRest.OpenedProperty, unit)
      case Some(open) if requestContext.property(OrmRest.OpenedProperty).isEmpty =>
        // another integration's unit (the servlet filter's, F-ORS-1 fixed in JAX-RS 1.1): joined, never ended here
        OrmRest.refusal(open.mode, modeOf(requestContext)).foreach(reason => throw new IllegalStateException(reason))
      case Some(_) => ()

  override def beforeWrite(requestContext: ContainerRequestContext, responseContext: ContainerResponseContext): Unit =
    OrmRest.opened(requestContext) match
      case Some(unit) if requestContext.property(OrmRest.DoneProperty).isEmpty =>
        requestContext.setProperty(OrmRest.DoneProperty, true)
        unit.beforeBody(failed = responseContext.status >= 400)
      case _ => ()

  override def afterCompletion(requestContext: ContainerRequestContext, failure: Option[Throwable]): Unit =
    OrmRest.opened(requestContext).foreach(_.end())

object OrmUnitOfWork:
  /** A provider whose scope comes from the request (`scopeOf`) and whose mode from `modeOf`, by default
    * [[OrmRest.modeOf]].
    */
  def apply(database: Database, scopeOf: ContainerRequestContext => SessionScope,
            modeOf: ContainerRequestContext => WorkMode = OrmRest.modeOf): OrmUnitOfWork =
    new OrmUnitOfWork(database, scopeOf, modeOf)

/** Binds a resource method's parameter of type [[Session]] to the request's unit of work's session (JAX-RS 10.7). */
@reflect final class OrmSessionBinder extends ParameterBinder[Session]:
  def binds(tpe: Type, annotations: Seq[Annotation]): Boolean = tpe.classSymbol.contains(OrmRest.SessionSymbol)

  def bind(context: BindingContext): Session = context.property(OrmRest.UnitProperty) match
    case Some(u: UnitOfWork) => u.session
    case _                   => throw new IllegalStateException(OrmRest.NoUnit)

/** The request's unit of work, as [[OrmUnitOfWork]] opened it. */
object OrmRest:
  /** A wait for the database as one of Servlet's suspensions (1.1, WP5), under `Waits.ServletSuspension`, the key
    * `scala-ee-orm-servlet`'s `OrmFilter.suspension` has too: whichever registers first, a wait runs inside it once.
    */
  val suspension: WaitInterceptor = new WaitInterceptor:
    def around[T](waiting: () => T): T = Suspension.run(waiting)
    override def key: String           = Waits.ServletSuspension

  /** The request's scope by its `Accept-Language` among `database`'s locales (1.1, WP2; `LocaleResolver.acceptLanguage`):
    * `OrmUnitOfWork(db, OrmRest.acceptLanguage(db))`.
    */
  def acceptLanguage(database: Database): ContainerRequestContext => SessionScope =
    request => SessionScope(locale = com.anjunar.scalaee.orm.LocaleResolver.acceptLanguage(request.getHeaderString("Accept-Language").orNull, database.locales))

  /** The request property that holds the [[UnitOfWork]]; the same name as the servlet filter's attribute. */
  final val UnitProperty = "com.anjunar.scalaee.orm.unit"

  /** The provider's priority: request filters run by ascending priority, so before authentication (1000); the
    * completions by descending priority, so `beforeWrite` commits after the others have run.
    */
  final val Priority = 500

  private[rs] final val DoneProperty   = "com.anjunar.scalaee.orm.unit.before-write"
  private[rs] final val OpenedProperty = "com.anjunar.scalaee.orm.unit.opened-by-rest"
  private[rs] final val NoUnit       = "no unit of work on this request: register OrmUnitOfWork (scala-ee-orm-rs)"
  private[rs] val SessionSymbol      = SymbolId("com/anjunar/scalaee/orm/Session#")

  def unit(requestContext: ContainerRequestContext): Option[UnitOfWork] = requestContext.property(UnitProperty) match
    case Some(u: UnitOfWork) => Some(u)
    case _                   => None

  /** The unit this provider opened for the request; `None` where it joined another integration's. */
  private[rs] def opened(requestContext: ContainerRequestContext): Option[UnitOfWork] =
    requestContext.property(OpenedProperty) match
      case Some(u: UnitOfWork) => Some(u)
      case _                   => None

  /** Why a resource method that asks for `wanted` cannot join a unit in mode `open` (design 4), or `None` where it can:
    *  - `Read` joins any unit;
    *  - `ConsistentRead(i)` joins a consistent read at `i`, or a write whose isolation is `i`;
    *  - `Write(o)` joins only a write: not a read-only one where `o` writes, and not another isolation where `o` names
    *    one. `RequiresNew` joins as `Required` does (it means the same in a unit); the open unit's time-out stays.
    */
  def refusal(open: WorkMode, wanted: WorkMode): Option[String] =
    def no(why: String) = Some(s"the request's unit of work, opened by another integration (the servlet filter), is $open; " +
      s"this resource method asks for $wanted: $why. Give the filter a mode that covers it (OrmFilter's modeOf), or map only one integration")
    (open, wanted) match
      case (_, WorkMode.Read) => None
      case (WorkMode.ConsistentRead(j), WorkMode.ConsistentRead(i)) =>
        if i == j then None else no("another isolation level")
      case (WorkMode.Write(p), WorkMode.ConsistentRead(i)) =>
        if p.isolation.contains(i) then None else no("the write's isolation is not the one asked for")
      case (WorkMode.Write(p), WorkMode.Write(o)) =>
        if p.readOnly && !o.readOnly then no("a writable transaction inside a read-only one")
        else if o.isolation.exists(i => !p.isolation.contains(i)) then no("another isolation level")
        else None
      case (_, WorkMode.Write(_))          => no("a write in a unit that only reads")
      case (_, WorkMode.ConsistentRead(_)) => no("one snapshot in a unit without a transaction")

  def session(requestContext: ContainerRequestContext): Session =
    unit(requestContext).fold(throw new IllegalStateException(NoUnit))(_.session)

  /** The mode of a request (design 4): the resource method's annotations, else its class's, else the HTTP method's. */
  def modeOf(requestContext: ContainerRequestContext): WorkMode =
    requestContext.resourceInfo match
      case None       => WorkMode.byMethod(requestContext.method)
      case Some(info) => modeOf(requestContext.method, info)

  /** The mode for a matched method; see [[OrmUnitOfWork]]. */
  def modeOf(httpMethod: String, info: ResourceInfo): WorkMode =
    val onMethod = info.resource.annotations.flatMap(_.instance)
    val onClass  = info.resourceClass.annotations.flatMap(_.instance)
    val own      = if onMethod.exists(isMode) then onMethod else if onClass.exists(isMode) then onClass else Nil
    if own.exists(_.isInstanceOf[Transactional]) then WorkMode.Write(TransactionalInterceptor.options(own))
    else if own.exists(_.isInstanceOf[ConsistentRead]) then
      WorkMode.ConsistentRead(TransactionalInterceptor.options(own).isolation.getOrElse(WorkMode.ConsistentRead().isolation))
    else if own.exists(_.isInstanceOf[ReadOnly]) then WorkMode.Read
    else WorkMode.byMethod(httpMethod)

  private def isMode(a: Any): Boolean = a match
    case _: Transactional | _: ConsistentRead | _: ReadOnly => true
    case _                                                  => false

/** A stale aggregate as `409 Conflict` (1.1, WP21, F-OV1): a client's document read at an older version
  * (`OrmJson.checkVersion`), or a save or commit that met another writer's version. The body is the message as text.
  * Register it with the application's providers (`.providers(Reflection.of[StaleAggregateMapper])`), unless the
  * application maps `StaleAggregate` itself.
  */
@reflect @Provider final class StaleAggregateMapper extends ExceptionMapper[StaleAggregate]:
  def toResponse(e: StaleAggregate): Response = Response.status(409).entity(e.getMessage).mediaType("text/plain").build()

/** A document without the version its change requires as `428 Precondition Required` (1.1, WP21, F-OV1). */
@reflect @Provider final class VersionRequiredMapper extends ExceptionMapper[VersionRequired]:
  def toResponse(e: VersionRequired): Response = Response.status(428).entity(e.getMessage).mediaType("text/plain").build()
