package com.anjunar.scalaee.orm.pilot.user.security

import java.time.LocalDateTime
import java.util.UUID

import scala.collection.mutable

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.pilot.user.{Credential, RegistrationRetention}
import com.anjunar.scalaee.orm.pilot.user.platform.TenantTransaction

/** The worker's work for one site, without its scheduling, CDI and mail (the application's platform): batches of the
  * retention, each in a transaction of its own, then the expired confirmation tokens. `now` is the application's `LocalDateTime` (WP12).
  */
final class RegistrationRetentionWorker(db: Database, mode: String, cancelMail: Credential => Unit = _ => ()):
  require(Set("off", "dry-run", "delete").contains(mode), "Invalid registration.cleanup.mode")
  private val cursors = mutable.Map.empty[String, UUID]

  final case class Report(accounts: Int, protectedAccounts: Int, expiredConfirmationTokens: Int)

  def runTenant(tenant: String, now: LocalDateTime = LocalDateTime.now()): Report =
    val cutoff = now.minus(FlowPurpose.EmailConfirmation.lifetime)
    val dryRun = mode == "dry-run"
    var batches = 0
    var candidates = 0
    var protectedAccounts = 0
    var more = true
    while batches < 10 && more do
      val batch = TenantTransaction(db, tenant)(RegistrationRetention.process(cutoff, cursors.get(tenant), dryRun)(cancelMail))
      candidates += batch.eligible
      protectedAccounts += batch.protectedAccounts
      batch.next match
        case Some(next) => cursors.update(tenant, next)
        case None       => cursors.remove(tenant)
      batches += 1
      more = batch.next.nonEmpty
    val expired = TenantTransaction(db, tenant):
      if dryRun then FlowToken.expiredConfirmationIds(now, 1000).size
      else FlowToken.removeExpiredConfirmations(now, 1000)
    Report(candidates, protectedAccounts, expired)
