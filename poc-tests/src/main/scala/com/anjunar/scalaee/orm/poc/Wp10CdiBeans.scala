package com.anjunar.scalaee.orm.poc

import java.util.UUID

import scala.collection.mutable

import com.anjunar.scalaee.cdi.context.{ApplicationScoped, RequestScoped}
import com.anjunar.scalaee.cdi.inject.{Produces, Singleton}
import com.anjunar.scalaee.cdi.event.{Observes, TransactionPhase}
import com.anjunar.scalaee.cdi.spi.BeanManager
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.cdi.{CurrentSession, ReadOnly, RequiresNew, Transactional}
import com.anjunar.scalaee.reflection.annotation.reflect

// WP10 (docs/uow/design.md 6.2, 6.3): transactional observers over the ORM's TransactionServices, and the options of
// @Transactional, for Wp10CdiSuite.

final case class Ping(n: Int)

/** Hears `Ping` in every phase. */
@reflect @ApplicationScoped class PhaseLog:
  private val lines = mutable.ArrayBuffer.empty[String]
  def heard(): List[String] = lines.toList
  def clear(): Unit         = lines.clear()
  def inProgress(@Observes p: Ping): Unit                                         = lines += s"in progress ${p.n}"
  def before(@Observes(during = TransactionPhase.BeforeCompletion) p: Ping): Unit =
    lines += s"before ${p.n}"
    if p.n == 98 then throw new IllegalStateException("a BeforeCompletion observer cannot veto")
  def success(@Observes(during = TransactionPhase.AfterSuccess) p: Ping): Unit =
    lines += s"success ${p.n}"
    if p.n == 99 then throw new IllegalStateException("an observer that fails after the commit")
  def failure(@Observes(during = TransactionPhase.AfterFailure) p: Ping): Unit       = lines += s"failure ${p.n}"
  def completion(@Observes(during = TransactionPhase.AfterCompletion) p: Ping): Unit = lines += s"completion ${p.n}"

/** Fires `Ping` inside a transaction of the request's session, and saves an order in it. */
@reflect @Transactional @RequestScoped class PingDesk(current: CurrentSession, bm: BeanManager):
  def ping(n: Int, id: UUID, fail: Boolean): Unit =
    val s = current.get
    val o = s.get[Order](id)
    o.note.set(Some(s"ping $n"))
    s.save(o)
    bm.getEvent.select[Ping].fire(Ping(n))
    if fail then throw new IllegalArgumentException("the method fails")

/** Fires `Ping` outside any transaction. */
@reflect @RequestScoped class OutsideDesk(bm: BeanManager):
  def ping(n: Int): Unit = bm.getEvent.select[Ping].fire(Ping(n))

/** The options of `@Transactional`. */
@reflect @Transactional @RequestScoped class OptionDesk(current: CurrentSession):
  /** The session of the call, and whether it is in a transaction. */
  @RequiresNew def inNew(): (Session, Boolean) = (current.get, current.get.inTransaction)

  @RequiresNew def saveInNew(id: UUID, note: String): Unit =
    val s = current.get
    val o = s.get[Order](id)
    o.note.set(Some(note))
    s.save(o)

  @ReadOnly def tryWrite(id: UUID): String =
    val s = current.get
    val o = s.get[Order](id)
    o.note.set(Some("read-only"))
    try { s.save(o); "saved" }
    catch case _: IllegalStateException => "refused"

/** The application's `SessionScopes` (design 6.1), for Wp10CurrentSuite: every request in French. */
@reflect @Singleton object OrmScopes:
  @Produces @Singleton def scopes: SessionScopes = SessionScopes.fixed(SessionScope(locale = Some("fr")))
