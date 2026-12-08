package com.anjunar.scalaee.orm.poc

import java.util.UUID

import scala.collection.mutable

import com.anjunar.scalaee.cdi.context.{ApplicationScoped, RequestScoped}
import com.anjunar.scalaee.cdi.event.Observes
import com.anjunar.scalaee.cdi.inject.{Produces, Singleton}
import com.anjunar.scalaee.cdi.spi.BeanManager
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.cdi.{CdiSaveEvents, CurrentSession, Saved, Transactional}
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.reflection.annotation.reflect

// Phase 4 (docs/phase4/report.md): an application of Scala EE CDI over the ORM's CDI module (8.3, 10.4), for
// Phase4CdiSuite: its Database as a producer, a request-scoped service with @Transactional methods, a save observer.

/** The application's database: a `@Singleton` producer, `Database` being final and so without a client proxy. */
@reflect @Singleton object OrmDatabases:
  var source: ConnectionSource = null
  @Produces @Singleton def database(bm: BeanManager): Database = new Database(source, observers = Seq(CdiSaveEvents(bm)))

/** A service of the request: every method runs in a transaction of the request's session. */
@reflect @Transactional @RequestScoped class OrderDesk(current: CurrentSession):
  def annotate(id: UUID, note: String): Boolean =
    val s = current.get
    val o = s.get[Order](id)
    o.note.set(Some(note))
    s.save(o)
  def annotateThenFail(id: UUID, note: String): Unit =
    annotate(id, note)
    throw new IllegalStateException("abort")
  def inTransaction(): Boolean = current.get.inTransaction

/** Hears the saves as CDI events. */
@reflect @ApplicationScoped class SaveLog:
  private val lines = mutable.ArrayBuffer.empty[String]
  def on(@Observes saved: Saved): Unit =
    lines += saved.changes.map(c => s"${c.kind} ${c.path} in transaction ${saved.session.inTransaction}").mkString(", ")
  def heard(): List[String] = lines.toList

/** WP2 step 6: the application's locale resolver as a request-scoped bean; the CDI session takes its locale. */
@reflect @RequestScoped class RequestLocales extends LocaleResolver:
  def current: Option[String] = RequestLocales.value

object RequestLocales:
  @volatile var value: Option[String] = None
