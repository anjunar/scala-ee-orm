package com.anjunar.scalaee.orm.cdi

import scala.annotation.StaticAnnotation

import com.anjunar.scalaee.annotation.Priority
import com.anjunar.scalaee.cdi.context.{ContextNotActiveException, RequestScoped}
import com.anjunar.scalaee.cdi.event.{Observes, TransactionPhase}
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.cdi.interceptor.{AroundInvoke, Interceptor, InterceptorBinding, InvocationContext}
import com.anjunar.scalaee.cdi.spi.{AfterBeanDiscovery, AfterDeploymentValidation, BeanManager, BeforeBeanDiscovery, BootstrapMode, Extension, TransactionServices}
import com.anjunar.scalaee.orm.{Database, EntityChange, Isolation, LocaleResolver, Propagation, SaveObserver, Session, SessionScope, SessionScopes, TransactionOptions, UnitOfWork}
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.reflection.annotation.reflect

/** The session of the active request context (8.3): opened on the first `get`, closed when the request context ends.
  * Inject this, never a `Session`: an application-scoped bean that kept a `Session` would keep one request's.
  *
  * 1.1 (WP10, docs/uow/design.md 6.1): where a unit of work runs for the request, opened by the servlet filter
  * (`scala-ee-orm-servlet`) or the REST provider (`scala-ee-orm-rs`), `get` answers that unit's session, read-only
  * when the unit reads; the extension attaches every unit of the application's `Database` bean to the request context
  * that is active when the unit opens. Without a unit, `get` opens the request's own session as in 1.0, in the scope
  * of the application's `SessionScopes` bean where there is one. After the unit has ended, `get` throws an
  * `IllegalStateException`; outside an active request context CDI throws `ContextNotActiveException`.
  */
@reflect trait CurrentSession:
  /** The request's session: its unit of work's, else its own, opened now if it is not open yet. Needs the application's
    * `Database` bean.
    */
  def get: Session

  /** Whether this request has a session: its unit's or its own. */
  def isOpen: Boolean

  /** Makes `session` the answer of [[get]] until the next call, `None` the request's own again; answers the one it
    * replaces (1.1, WP10: the session of a `@RequiresNew` call, docs/uow/design.md 6.2). For the ORM's interceptor.
    */
  def swap(session: Option[Session]): Option[Session] =
    throw new UnsupportedOperationException("this CurrentSession cannot swap its session")

  /** Makes `unit`'s session the request's (1.1, design 6.1). A second unit in one request, while the first runs, is an
    * `IllegalStateException`: the servlet filter and the REST provider were both mapped. For the ORM's extension.
    */
  def attach(unit: UnitOfWork): Unit =
    throw new UnsupportedOperationException("this CurrentSession cannot attach a unit of work")

  /** The request's unit of work, where one was attached (1.1). */
  def unit: Option[UnitOfWork] = None

/** The request-scoped instance behind [[CurrentSession]]'s client proxy; its own session opens in `scope()` (1.1). */
final class RequestSession(database: () => Database, scope: () => SessionScope) extends CurrentSession:
  private var opened: Option[Session]       = None
  private var replaced: Option[Session]     = None
  private var attached: Option[UnitOfWork]  = None

  /** The instance of 1.0: its own session without a scope. */
  def this(database: () => Database) = this(database, () => SessionScope())

  def get: Session = replaced match
    case Some(s) => s
    case None =>
      attached match
        case Some(u) =>
          if u.ended then throw new IllegalStateException("the request's unit of work has ended: its session is closed (docs/uow/design.md 6.1)")
          u.session
        case None =>
          opened match
            case Some(s) => s
            case None =>
              val s = database().openSession(scope = scope())
              opened = Some(s)
              s

  def isOpen: Boolean = replaced.isDefined || attached.isDefined || opened.isDefined

  override def swap(session: Option[Session]): Option[Session] =
    val before = replaced
    replaced = session
    before

  override def attach(unit: UnitOfWork): Unit = attached match
    case Some(u) if !(u eq unit) && !u.ended =>
      throw new IllegalStateException("a second unit of work in one request: map the servlet filter or the REST provider, not both (docs/orm-rs/report.md, F-ORS-1)")
    case _ => attached = Some(unit)

  override def unit: Option[UnitOfWork] = attached

  /** Ends the request's own session with the request context; closing writes nothing (4.1). A unit's session is its
    * unit's to end.
    */
  def close(): Unit =
    opened.foreach(_.close())
    opened = None

/** What one save wrote (8.4), fired as a synchronous CDI event by [[CdiSaveEvents]]: after the statement, or inside a
  * transaction after its commit, never after a rollback. `@Observes saved: Saved` hears every save of every session.
  */
final case class Saved(session: Session, changes: Vector[EntityChange])

/** The [[SaveObserver]] that fires [[Saved]] through the container: pass it to the application's `Database`
  * (`new Database(source, observers = Seq(CdiSaveEvents(beanManager)))`). An observer's exception reaches the caller of
  * `save` or `transaction`, after the write.
  */
final class CdiSaveEvents(beanManager: BeanManager) extends SaveObserver:
  def saved(session: Session, changes: Vector[EntityChange]): Unit =
    beanManager.getEvent.select[Saved].fire(Saved(session, changes))

/** Runs a business method in a transaction of the request's session (4.5, 8.3): `BEGIN` before it, `COMMIT` after it,
  * `ROLLBACK` when it throws. A call inside a transaction joins it. On a class, every business method. Beside it
  * (1.1, WP10, docs/uow/design.md 6.2), the options [[RequiresNew]], [[ReadOnly]], [[TransactionTimeout]] and
  * [[IsolationLevel]], on the method or its class.
  */
@reflect @InterceptorBinding final class Transactional extends StaticAnnotation

/** With [[Transactional]]: the method runs in a new session and its own transaction, committed when it returns,
  * whatever the caller's does (design 2.2); [[CurrentSession.get]] answers that session during the call. On SQLite
  * refused inside a write transaction (design 7).
  */
@reflect @InterceptorBinding final class RequiresNew extends StaticAnnotation

/** With [[Transactional]]: a read-only transaction; saves and deletes in it are refused before any statement (design 2.3). */
@reflect @InterceptorBinding final class ReadOnly extends StaticAnnotation

/** With [[Transactional]]: the transaction's time-out (design 2.3); a joined call can only shorten it. */
@reflect @InterceptorBinding final class TransactionTimeout(val seconds: Int) extends StaticAnnotation

/** With [[Transactional]]: the isolation level (design 2.3); a call that joins a transaction of another level is refused. */
@reflect @InterceptorBinding final class IsolationLevel(val value: Isolation) extends StaticAnnotation

/** The interceptor of [[Transactional]], early among the libraries' interceptors so that the application's run inside
  * the transaction. It reads the options among the call's interceptor bindings.
  */
@reflect @Interceptor @Transactional @Priority(Interceptor.Priority.LibraryBefore + 200)
class TransactionalInterceptor(current: CurrentSession):
  @AroundInvoke def around(ctx: InvocationContext): Any =
    val options = TransactionalInterceptor.options(ctx.interceptorBindings.flatMap(_.instance))
    val session = current.get
    if options == TransactionOptions() then session.transaction(ctx.proceed())
    else if options.propagation == Propagation.RequiresNew then
      session.transactionWith(options) {
        val before = current.swap(Some(Session.current))
        try ctx.proceed()
        finally current.swap(before)
      }
    else session.transactionWith(options)(ctx.proceed())

object TransactionalInterceptor:
  /** The options the annotations name (design 6.2). */
  def options(annotations: Iterable[Any]): TransactionOptions =
    annotations.foldLeft(TransactionOptions()) { (o, a) =>
      a match
        case _: RequiresNew        => o.copy(propagation = Propagation.RequiresNew)
        case _: ReadOnly           => o.copy(readOnly = true)
        case t: TransactionTimeout => o.copy(timeout = Some(scala.concurrent.duration.FiniteDuration(t.seconds.toLong, "s")))
        case i: IsolationLevel     => o.copy(isolation = Some(i.value))
        case _                     => o
    }

/** CDI's `TransactionServices` (1.1, WP10, docs/uow/design.md 6.3) over the request's session: an observer with
  * `during = BeforeCompletion` hears it from `beforeCommit`, without a veto (a failure is swallowed, the container logs
  * its own); `AfterSuccess` from `afterCommit`, `AfterFailure` from `afterRollback`, `AfterCompletion` from
  * `afterCompletion`, which alone hears a commit whose outcome is unknown. Active while the request's session (or a
  * `@RequiresNew` call's) runs a transaction; no session is opened only to ask.
  */
final class OrmTransactionServices(current: CurrentSession) extends TransactionServices:
  def isActive: Boolean =
    try current.isOpen && current.get.inTransaction
    catch case scala.util.control.NonFatal(_) => false // no active request context

  def register(phase: TransactionPhase, notify: () => Unit): Unit =
    def safe(): Unit = try notify() catch case scala.util.control.NonFatal(_) => ()
    val s = current.get
    phase match
      case TransactionPhase.BeforeCompletion => s.beforeCommit(safe())
      case TransactionPhase.AfterSuccess     => s.afterCommit(safe())
      case TransactionPhase.AfterFailure     => s.afterRollback(safe())
      case TransactionPhase.AfterCompletion  => s.afterCompletion(_ => safe())
      case TransactionPhase.InProgress       => notify()


/** The ORM's CDI integration (8.3, 10.4): the request-scoped [[CurrentSession]] over the application's `Database` bean,
  * and the [[Transactional]] interceptor. The application declares its `Database`, usually as a `@Singleton` producer
  * (a final class has no client proxy), with [[CdiSaveEvents]] among its observers if it wants [[Saved]] events.
  * Extensions are found as Reflection's subtypes of `Extension`; with discovery disabled, pass this one explicitly
  * (`addExtensions(OrmExtension())`). The client proxy of `CurrentSession` is generated in this module.
  */
@reflect final class OrmExtension extends Extension:

  def types(@Observes event: BeforeBeanDiscovery): Unit =
    val _ = event.addAnnotatedType(Reflection.of[TransactionalInterceptor])

  def beans(@Observes event: AfterBeanDiscovery): Unit =
    val _ = event
      .addBean[CurrentSession]()
      .types(Reflection.typeOf[CurrentSession], Reflection.typeOf[Any])
      .scope[RequestScoped]
      .produceWith[CurrentSession] { lookup =>
        val scopes  = lookup.select[SessionScopes]
        val locales = lookup.select[LocaleResolver] // 1.1 (WP2): the locale alone, where the application has no SessionScopes
        new RequestSession(() => lookup.select[Database].get, () =>
          if scopes.isResolvable then scopes.get.current
          else if locales.isResolvable then SessionScope(locale = locales.get.current)
          else SessionScope())
      }
      .destroyWith((s, _) =>
        s match
          case r: RequestSession => r.close()
          case _                 => ()
      )
    // 1.1 (WP10, design 6.3): the transactions CDI's transactional observers wait for
    val _ = event
      .addBean[TransactionServices]()
      .types(Reflection.typeOf[TransactionServices], Reflection.typeOf[Any])
      .scope[Singleton]
      .produceWith[TransactionServices](lookup => new OrmTransactionServices(lookup.select[CurrentSession].get))

  /** 1.1 (WP10, design 6.1): every unit of work of the application's `Database` bean is attached to the request
    * context active when it opens, whichever integration opened it; a unit outside a request context (a job) is left
    * alone. The `Database` bean is made here, once, so it must be `@Singleton` or `@ApplicationScoped`, as 8.3 says.
    * Nothing is made in CDI's validation mode (`cdiValidate`, 12.5), which refuses contextual instances and client
    * proxies (F-AS24); the other observers only declare types and beans.
    */
  def units(@Observes event: AfterDeploymentValidation, beanManager: BeanManager): Unit =
    if beanManager.bootstrapMode == BootstrapMode.Run then
      val databases = beanManager.createInstance().select[Database]
      if databases.isResolvable then
        val current = beanManager.createInstance().select[CurrentSession].get
        databases.get.onUnitOfWork { unit =>
          try current.attach(unit)
          catch case _: ContextNotActiveException => ()
        }


object OrmExtension:
  def apply(): OrmExtension = new OrmExtension
