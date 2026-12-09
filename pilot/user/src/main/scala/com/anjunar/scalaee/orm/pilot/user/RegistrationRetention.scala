package com.anjunar.scalaee.orm.pilot.user

import java.time.LocalDateTime
import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.ConstraintKind
import com.anjunar.scalaee.orm.pilot.user.platform.{Media, Rows}
import com.anjunar.scalaee.orm.pilot.user.security.FlowToken
import com.anjunar.scalaee.reflection.Reflection

/** Only the account and its registration data are eligible for automatic deletion. */
object RegistrationRetention:
  private val BatchSize = 100

  final case class Batch(next: Option[UUID], eligible: Int, protectedAccounts: Int)

  def process(cutoff: LocalDateTime, after: Option[UUID], dryRun: Boolean)(cancelMail: Credential => Unit)(using s: Session): Batch =
    val ids = User.expiredRegistrationIds(cutoff, after, BatchSize)
    if ids.isEmpty then Batch(None, 0, 0)
    else
      val references        = foreignKeys()
      var eligible          = 0
      var protectedAccounts = 0
      ids.foreach { id =>
        // The application's `em.find(…, PESSIMISTIC_WRITE)`: a locking load, the lock on the root row (4.5)
        val user =
          if dryRun then s.find[User](id)
          else try Some(s.get[User](id, lock = true)) catch case _: NotFound => None
        user.filter(isExpiredRegistration(_, cutoff)).foreach { user =>
          if hasBusinessReferences(user, references) then protectedAccounts += 1
          else
            eligible += 1
            if !dryRun then
              cancelMail(UserAdministration.credentials(user).head)
              FlowToken.removeForUser(user)
              // The account cascades to its own profile, addresses and credentials (owned, `on delete cascade`)
              s.delete(user)
        }
      }
      Batch(Option.when(ids.size == BatchSize)(ids.last), eligible, protectedAccounts)

  private def isExpiredRegistration(user: User, cutoff: LocalDateTime)(using Session): Boolean =
    val credentials = UserAdministration.credentials(user)
    !user.created.get.isAfter(cutoff) && !user.locked.get && user.image.get.id.isEmpty && user.info.get.isEmpty &&
    user.address.get.isEmpty && user.membershipRoles.isEmpty && user.emails.size == 1 && credentials.length == 1 &&
    credentials.forall { credential =>
      (credential.isInstanceOf[PasswordCredential] || credential.isInstanceOf[WebAuthnCredential]) &&
      UserAdministration.roleNames(user).toSet == Set(UserAdministration.Guest) && user.membershipRoles.isEmpty
    }

  /** A foreign key into one of the account's tables. `columns` without the tenant column of a tenant's key (8.1). */
  private final case class Reference(table: String, column: String, restrictive: Boolean):
    def exists(id: UUID)(using s: Session): Boolean =
      // Only names from the catalogue reach the text; the id is bound. A dynamic table is no declared source (F-UP14):
      // a tenant-scoped table of the ORM would be refused here, which the account's own tables are not.
      def quoted(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""
      s.rows(Fragment(Seq(s"select 1 as hit from ${quoted(table)} where ${quoted(column)} = ", "::uuid limit 1"), Seq(id))).nonEmpty

  private val accountTable    = "Core#User"
  private val emailTable      = "Core#Email"
  private val credentialTable = "Core#Credential"

  /** The account's own tables reference it `on delete cascade`, as the ORM derives them (3.1): the application named its
    * owned tables and found the join table in Hibernate's metamodel; here the ORM's schema says which keys are owned.
    * The flow tokens go before the account (`FlowToken.removeForUser`).
    */
  private def foreignKeys()(using s: Session): Map[String, Seq[Reference]] =
    val schema = s.db.schema(Reflection.of[User], Reflection.of[Role], Reflection.of[Media], Reflection.of[FlowToken])
    val owned = (for
      t <- schema.tables
      c <- t.constraints if c.kind == ConstraintKind.ForeignKey && c.cascade
    yield (t.name, c.columns.last, c.references.get)).toSet + (("Security#FlowToken", "user_id", accountTable)) +
      (("Security#FlowToken", "credential_id", credentialTable)) // a key since WP19 (D-S1), as in the application
    Seq(accountTable, emailTable, credentialTable).map { name =>
      val rows = s.rows(sql"""select c.conrelid::regclass::text as tbl, a.attname as col, c.confdeltype as rule
          from pg_constraint c join pg_attribute a on a.attrelid = c.conrelid and a.attnum = c.conkey[cardinality(c.conkey)]
          where c.contype = 'f' and c.confrelid = ${"\"" + name + "\""}::regclass""")
      name -> rows.map { r =>
        val table = Rows.text(r, "tbl").stripPrefix("\"").stripSuffix("\"").replace("\"\"", "\"")
        Reference(table, Rows.text(r, "col"), restrictive = Set("a", "r")(Rows.text(r, "rule")))
      }.filterNot(r => owned((r.table, r.column, name)))
    }.toMap

  private def hasBusinessReferences(user: User, references: Map[String, Seq[Reference]])(using Session): Boolean =
    val email      = user.emails.iterator.next()
    val credential = email.credentials.iterator.next()
    Seq(accountTable -> user.id.get, emailTable -> email.id.get, credentialTable -> credential.id.get).exists { (table, id) =>
      // A restrictive key also stops the deletion if a new reference races with the checks
      references(table).exists(ref => !ref.restrictive || ref.exists(id))
    }
