package com.anjunar.stack.platform.tenant

import jakarta.persistence.EntityManager
import jakarta.transaction.{Status, TransactionManager}

import scala.util.control.NonFatal

/**
 * Work outside a request, such as a TenantWorker's batch: the tenant's scope, a JTA transaction of its own and a session
 * opened for it, committed when the work returns and rolled back when it fails. The caller opens the session, so it
 * chooses the locale of translated fields; the transaction runs on the calling thread.
 */
object TenantTransaction {

  def apply[A](transactions: TransactionManager, tenant: String, timeoutSeconds: Option[Int] = None)(
    session: => EntityManager
  )(work: EntityManager => A): A = TenantScope.run(tenant)(withoutTenant(transactions, timeoutSeconds)(session)(work))

  /** The same transaction for work across all sites, such as the operator's monitoring, which names no tenant. */
  def withoutTenant[A](transactions: TransactionManager, timeoutSeconds: Option[Int] = None)(
    session: => EntityManager
  )(work: EntityManager => A): A = {
    timeoutSeconds.foreach(transactions.setTransactionTimeout)
    transactions.begin()
    var em: EntityManager = null
    try {
      em = session
      em.joinTransaction()
      val result = work(em)
      transactions.commit()
      result
    } catch {
      case NonFatal(error) =>
        if (transactions.getStatus != Status.STATUS_NO_TRANSACTION)
          try transactions.rollback()
          catch {
            case NonFatal(failure) =>
              error.addSuppressed(failure)
          }
        throw error
    } finally
      if (em != null)
        em.close()
  }
}
