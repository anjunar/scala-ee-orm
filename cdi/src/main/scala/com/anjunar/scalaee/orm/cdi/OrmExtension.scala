package com.anjunar.scalaee.orm.cdi

import scala.annotation.StaticAnnotation

import com.anjunar.scalaee.annotation.Priority
import com.anjunar.scalaee.cdi.context.RequestScoped
import com.anjunar.scalaee.cdi.event.{Observes, TransactionPhase}
import com.anjunar.scalaee.cdi.inject.Singleton
import com.anjunar.scalaee.cdi.interceptor.{AroundInvoke, Interceptor, InterceptorBinding, InvocationContext}
import com.anjunar.scalaee.cdi.spi.{AfterBeanDiscovery, BeanManager, BeforeBeanDiscovery, Extension, TransactionServices}
import com.anjunar.scalaee.orm.{Database, EntityChange, Isolation, Propagation, SaveObserver, Session, TransactionOptions}
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.reflection.annotation.reflect

/** The session of the active request context (8.3): opened on the first `get`, closed when the request context ends.
  * Inject this, never a `Session`: an application-scoped bean that kept a `Session` would keep one request's.
  */
@reflect trait CurrentSession:
  /** The request's session, opened now if it is not open yet. Needs the application's `Database` bean. */
  def get: Session

  /** Whether this request has opened its session. */
  def isOpen: Boolean

  /** Makes `session` the answer of [[get]] until the next call, `None` the request's own again; answers the one it
    * replaces (1.1, WP10: the session of a `@RequiresNew` call, docs/uow/design.md 6.2). For the ORM's interceptor.
    */
  def swap(session: Option[Session]): Option[Session] =
    throw new UnsupportedOperationException("this CurrentSession cannot swap its session")

/** The request-scoped instance behind [[CurrentSession]]'s client proxy. */
final class RequestSession(database: () => Database) extends CurrentSession:
  private var opened: Option[Session]   = None
  private var replaced: Option[Session] = None

  def get: Session = replaced match
    case Some(s) => s
    case None =>
      opened match
        case Some(s) => s
        case None =>
          val s = database().openSession()
          opened = Some(s)
          s

  def isOpen: Boolean = replaced.isDefined || opened.isDefined

  override def swap(session: Option[Session]): Option[Session] =
    val before = replaced
    replaced = session
    before


  /** Ends the session with the request context; closing writes nothing (4.1). */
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
      .produceWith[CurrentSession](lookup => new RequestSession(() => lookup.select[Database].get))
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

object OrmExtension:
  def apply(): OrmExtension = new OrmExtension
