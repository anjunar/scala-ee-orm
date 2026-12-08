package com.anjunar.stack.user.security

import com.anjunar.stack.platform.config.ExternalConfig
import com.anjunar.stack.platform.tenant.{TenantDirectory, TenantTransaction, TenantWorker}
import com.anjunar.stack.user.{RegistrationRetention, UserFeature}
import com.anjunar.stack.user.security.RegistrationStatistics.Event
import jakarta.annotation.PreDestroy
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.persistence.EntityManagerFactory
import jakarta.transaction.TransactionManager
import org.slf4j.LoggerFactory

import java.time.{Instant, LocalDateTime}
import java.util
import java.util.concurrent.{Executors, ScheduledExecutorService, TimeUnit}
import scala.collection.mutable
import scala.compiletime.uninitialized
import scala.util.control.NonFatal

@ApplicationScoped
class RegistrationRetentionWorker extends TenantWorker {
  @Inject
  var factory: EntityManagerFactory = uninitialized
  @Inject
  var transactions: TransactionManager = uninitialized
  @Inject
  var directory: TenantDirectory = uninitialized
  @Inject
  var challenges: RegistrationChallenge = uninitialized
  @Inject
  var statistics: RegistrationStatistics = uninitialized
  @Inject
  var accountMail: AccountMailService = uninitialized

  private val log = LoggerFactory.getLogger(classOf[RegistrationRetentionWorker])
  private val mode = ExternalConfig.load().value("registration.cleanup.mode", "dry-run")
  require(Set("off", "dry-run", "delete").contains(mode), "Invalid registration.cleanup.mode")
  private val cursors = mutable.Map.empty[String, util.UUID]
  private var worker: ScheduledExecutorService = null

  override def start(ids: Seq[String]): Unit = synchronized {
    if (worker == null) {
      worker = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().name("registration-retention").daemon(true).factory()
      )
      worker.scheduleWithFixedDelay(() => challenges.prune(Instant.now()), 1, 1, TimeUnit.MINUTES)
      worker.scheduleWithFixedDelay(() => run(ids), 1, 15, TimeUnit.MINUTES)
    }
  }

  @PreDestroy
  def stop(): Unit = synchronized {
    if (worker != null)
      worker.shutdownNow()
    worker = null
  }

  private def run(ids: Seq[String]): Unit = {
    try {
      if (mode != "off") {
        val active = directory.sites.filter(_.has(UserFeature.Name)).map(_.id).toSet
        ids
          .filter(active)
          .foreach { tenant =>
            try runTenant(tenant)
            catch {
              // SQL or user data from the cause must not reach the registration log.
              case NonFatal(error) =>
                log.warn("Registration retention failed for {} ({})", tenant, error.getClass.getSimpleName)
            }
          }
      }
      val snapshot = statistics.snapshot
      val totals = Event.values.map(event => s"$event=${snapshot(event)}").mkString(" ")
      log.info(s"Registration counters $totals")
    } catch {
      case NonFatal(error) =>
        log.warn("Registration maintenance failed ({})", error.getClass.getSimpleName)
    }
  }

  private def runTenant(tenant: String): Unit = {
    val now = LocalDateTime.now()
    val cutoff = now.minus(FlowPurpose.EmailConfirmation.lifetime)
    val dryRun = mode == "dry-run"
    var batches = 0
    var candidates = 0
    var protectedAccounts = 0
    var more = true
    while (batches < 10 && more) {
      val batch =
        TenantTransaction(transactions, tenant)(factory.createEntityManager()) { em =>
          RegistrationRetention.process(cutoff, cursors.getOrElse(tenant, null), dryRun)(
            accountMail.cancelRegistration(_)(using em)
          )(using em)
        }
      candidates += batch.eligible
      protectedAccounts += batch.protectedAccounts
      if (!dryRun)
        statistics.record(Event.DeletedAccounts, batch.eligible)
      batch.next match {
        case Some(next) =>
          cursors.update(tenant, next)
        case None =>
          cursors.remove(tenant)
      }
      batches += 1
      more = batch.next.nonEmpty
    }
    val expired =
      TenantTransaction(transactions, tenant)(factory.createEntityManager()) { em =>
        if (dryRun)
          FlowToken.expiredConfirmationIds(now, 1000)(using em).size()
        else {
          accountMail.eraseExpiredRegistrations(now)(using em)
          FlowToken.removeExpiredConfirmations(now, 1000)(using em)
        }
      }
    log.info(
      s"Registration retention for $tenant in $mode mode accounts=$candidates protected=$protectedAccounts expiredConfirmationTokens=$expired"
    )
  }
}
