package com.anjunar.scalaee.orm.pilot.user.platform

import com.anjunar.scalaee.orm.*

/** Work outside a request, such as a worker's batch: the tenant's session and one transaction, committed when the work
  * returns, rolled back when it fails. The application's time-out (`setTransactionTimeout`) has no counterpart yet
  * (A-O3, docs/uow/design.md).
  */
object TenantTransaction:
  def apply[A](db: Database, tenant: String, locale: Option[String] = None)(work: Session ?=> A): A =
    db.sessionIn(SessionScope(Some(tenant), locale)):
      val s = Session.current
      s.transaction(work(using s))
