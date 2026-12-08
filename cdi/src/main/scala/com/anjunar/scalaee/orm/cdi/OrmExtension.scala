package com.anjunar.scalaee.orm.cdi

import scala.annotation.StaticAnnotation

import com.anjunar.scalaee.annotation.Priority
import com.anjunar.scalaee.cdi.context.RequestScoped
import com.anjunar.scalaee.cdi.event.Observes
import com.anjunar.scalaee.cdi.interceptor.{AroundInvoke, Interceptor, InterceptorBinding, InvocationContext}
import com.anjunar.scalaee.cdi.spi.{AfterBeanDiscovery, BeanManager, BeforeBeanDiscovery, Extension}
import com.anjunar.scalaee.orm.{Database, EntityChange, SaveObserver, Session}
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

/** The request-scoped instance behind [[CurrentSession]]'s client proxy. */
final class RequestSession(database: () => Database) extends CurrentSession:
  private var opened: Option[Session] = None

  def get: Session = opened match
    case Some(s) => s
    case None =>
      val s = database().openSession()
      opened = Some(s)
      s

  def isOpen: Boolean = opened.isDefined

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
  * `ROLLBACK` when it throws. A call inside a transaction joins it. On a class, every business method.
  */
@reflect @InterceptorBinding final class Transactional extends StaticAnnotation

/** The interceptor of [[Transactional]], early among the libraries' interceptors so that the application's run inside
  * the transaction.
  */
@reflect @Interceptor @Transactional @Priority(Interceptor.Priority.LibraryBefore + 200)
class TransactionalInterceptor(current: CurrentSession):
  @AroundInvoke def around(ctx: InvocationContext): Any = current.get.transaction(ctx.proceed())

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

object OrmExtension:
  def apply(): OrmExtension = new OrmExtension
