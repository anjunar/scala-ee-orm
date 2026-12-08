package com.anjunar.scalaee.orm.rs

import scala.annotation.StaticAnnotation

import com.anjunar.scalaee.annotation.Priority
import com.anjunar.scalaee.orm.{Database, Session, SessionScope, SessionScopes, UnitOfWork, WorkMode}
import com.anjunar.scalaee.orm.cdi.{ReadOnly, Transactional, TransactionalInterceptor}
import com.anjunar.scalaee.reflection.{Annotation, SymbolId, Type}
import com.anjunar.scalaee.reflection.annotation.reflect
import com.anjunar.scalaee.rs.container.{ContainerRequestContext, ContainerRequestFilter, ContainerResponseContext, RequestCompletion, ResourceInfo}
import com.anjunar.scalaee.rs.ext.{BindingContext, ParameterBinder}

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
  * A unit opened by the servlet filter of `scala-ee-orm-servlet` is not seen here, since a request's properties are
  * not the servlet request's attributes; map one or the other.
  */
@reflect @Priority(OrmRest.Priority)
final class OrmUnitOfWork private (database: Database, scopeOf: ContainerRequestContext => SessionScope,
                                   modeOf: ContainerRequestContext => WorkMode) extends ContainerRequestFilter, RequestCompletion:

  /** Each request's scope from `scopes` (design 3), its mode by [[OrmRest.modeOf]]. */
  def this(database: Database, scopes: SessionScopes) = this(database, _ => scopes.current, OrmRest.modeOf)

  def filter(requestContext: ContainerRequestContext): Unit =
    if OrmRest.unit(requestContext).isEmpty then
      val unit = new UnitOfWork(database, scopeOf(requestContext), modeOf(requestContext))
      requestContext.setProperty(OrmRest.UnitProperty, unit)

  override def beforeWrite(requestContext: ContainerRequestContext, responseContext: ContainerResponseContext): Unit =
    OrmRest.unit(requestContext) match
      case Some(unit) if requestContext.property(OrmRest.DoneProperty).isEmpty =>
        requestContext.setProperty(OrmRest.DoneProperty, true)
        unit.beforeBody(failed = responseContext.status >= 400)
      case _ => ()

  override def afterCompletion(requestContext: ContainerRequestContext, failure: Option[Throwable]): Unit =
    OrmRest.unit(requestContext).foreach(_.end())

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
  /** The request property that holds the [[UnitOfWork]]; the same name as the servlet filter's attribute. */
  final val UnitProperty = "com.anjunar.scalaee.orm.unit"

  /** The provider's priority: request filters run by ascending priority, so before authentication (1000); the
    * completions by descending priority, so `beforeWrite` commits after the others have run.
    */
  final val Priority = 500

  private[rs] final val DoneProperty = "com.anjunar.scalaee.orm.unit.before-write"
  private[rs] final val NoUnit       = "no unit of work on this request: register OrmUnitOfWork (scala-ee-orm-rs)"
  private[rs] val SessionSymbol      = SymbolId("com/anjunar/scalaee/orm/Session#")

  def unit(requestContext: ContainerRequestContext): Option[UnitOfWork] = requestContext.property(UnitProperty) match
    case Some(u: UnitOfWork) => Some(u)
    case _                   => None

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
