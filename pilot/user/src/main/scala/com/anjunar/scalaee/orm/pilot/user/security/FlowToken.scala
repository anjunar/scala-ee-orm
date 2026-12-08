package com.anjunar.scalaee.orm.pilot.user.security

import java.time.LocalDateTime
import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.pilot.user.{Credential, EMail, User, UserAdministration}
import com.anjunar.scalaee.orm.pilot.user.platform.{AbstractEntity, Rows}
import com.anjunar.scalaee.property.Property

/** A persisted flow secret. Only its SHA-256 hash is stored; it can be redeemed once until it expires.
  *
  * The application references the credential (`@ManyToOne credential`, a foreign key into `Core#Credential`). A
  * credential is owned by an address owned by an account, and a `Ref` points at roots only (3.2): the token holds the
  * account as a reference and the credential's id as a plain value, without a foreign key (F-UP3). The two indexes are
  * the application's, composite on the class since 1.1 (WP13, A-O4, F-UP6), under the derived names.
  */
@Table("Security#FlowToken") @SchemaId("7437d227")
@Index("", "purpose", "secretHash") @Index("", "credential", "purpose")
final class FlowToken extends AbstractEntity:
  @SchemaId("747a4760") @Column(length = 40) val purpose                        = Property(FlowPurpose.EmailConfirmation)
  val user                                                            = Property(Ref.empty[User])
  @SchemaId("74eabe60") @Column("credential_id") val credential        = Property(new UUID(0L, 0L))
  @SchemaId("75777e7c") @Column(length = 64) val secretHash                      = Property("")
  @SchemaId("75e6dc88") val expiresAt                                 = Property(LocalDateTime.of(1970, 1, 1, 0, 0))
  @SchemaId("77045f5a") val usedAt                                    = Property(Option.empty[LocalDateTime])

  /** The credential in its account (F-UP3: loads the account). */
  def credentialIn(using Session): Option[Credential] =
    UserAdministration.credentials(user.get.get).find(_.id.get == credential.get)

object FlowToken:
  def issue(purpose: FlowPurpose, owner: User, credential: Credential, secret: String, now: LocalDateTime): FlowToken =
    val t = FlowToken()
    t.purpose.set(purpose); t.user.set(Ref.of(owner)); t.credential.set(credential.id.get)
    t.secretHash.set(FlowSecrets.hash(secret)); t.expiresAt.set(now.plus(purpose.lifetime))
    t

  def expiredConfirmationIds(now: LocalDateTime, maximum: Int)(using s: Session): Vector[UUID] =
    s.query[FlowToken].where(t => t.purpose === FlowPurpose.EmailConfirmation && t.expiresAt <= now)
      .select(_.id.col).orderBy(_.expiresAt.asc).limit(maximum).list

  def removeExpiredConfirmations(now: LocalDateTime, maximum: Int)(using s: Session): Int =
    val ids = expiredConfirmationIds(now, maximum)
    if ids.isEmpty then 0 else s.deleteWhere[FlowToken](_.id.isIn(ids))

  def removeForCredentials(credentials: Seq[Credential])(using s: Session): Unit =
    if credentials.nonEmpty then s.deleteWhere[FlowToken](_.credential.isIn(credentials.map(_.id.get)))

  def removeForUser(user: User)(using s: Session): Unit = s.deleteWhere[FlowToken](_.user.is(user))

  /** Redeems a bearer secret such as a reset link and answers whose it was. */
  def redeem(purpose: FlowPurpose, secret: String, now: LocalDateTime)(using s: Session): Option[(User, Credential)] =
    open(purpose, secret, now, None).flatMap(t => t.credentialIn.map(t.user.get.get -> _))

  /** Redeems a secret that only counts for the given credential, such as a confirmation code. */
  def redeem(purpose: FlowPurpose, credential: Credential, secret: String, now: LocalDateTime)(using Session): Boolean =
    open(purpose, secret, now, Some(credential.id.get)).nonEmpty

  def revoke(purpose: FlowPurpose, credential: Credential, now: LocalDateTime = LocalDateTime.now())(using s: Session): Unit =
    s.update[FlowToken].set(_.usedAt := Some(now))
      .where(t => t.purpose === purpose && t.credential === credential.id.get && t.usedAt.isEmpty).execute()

  private def open(purpose: FlowPurpose, secret: String, now: LocalDateTime, credential: Option[UUID])(using s: Session): Option[FlowToken] =
    if Option(secret).forall(_.trim.isEmpty) then None
    else
      var q = s.query[FlowToken].where(t =>
        t.purpose === purpose && t.secretHash === FlowSecrets.hash(secret) && t.usedAt.isEmpty && t.expiresAt > now)
      credential.foreach(c => q = q.where(_.credential === c))
      q.list.headOption.filter { token =>
        // Redeemed once: only the update that finds it unused wins
        s.update[FlowToken].set(_.usedAt := Some(now)).where(t => t.id === token.id.get && t.usedAt.isEmpty).execute() == 1
      }

  def currentByHash(purpose: FlowPurpose, hash: String, now: LocalDateTime)(using s: Session): Boolean =
    s.query[FlowToken].where(t => t.purpose === purpose && t.secretHash === hash && t.usedAt.isEmpty && t.expiresAt > now).exists

  /** Short confirmation codes can collide, so an outbox message must also match its recipient. The application's path
    * `t.credential.email.value` crosses into another aggregate's owned rows (F-UP3): SQL over the account's tables.
    */
  def confirmationForRecipient(hash: String, recipient: String, now: LocalDateTime, credential: Option[UUID])(using s: Session): Boolean =
    val scope = credential.fold(sql"")(c => sql" and t.credential_id = ${c}::uuid")
    val base = sql"""select t.id from "Security#FlowToken" t join "Core#Credential" c on c.id = t.credential_id
          join "Core#Email" e on e.id = c.e_mail_id where t.purpose = ${FlowPurpose.EmailConfirmation} and t.secret_hash = ${hash}
          and lower(e.value) = ${EMail.canonical(recipient)} and t.used_at is null and t.expires_at > ${now}::timestamp"""
    s.rows(concat(base, scope, " limit 1").from[FlowToken].from[User]).nonEmpty

  // Fragments do not compose (F-UP14): the pilot joins two by hand
  private def concat(a: Fragment, b: Fragment, tail: String): Fragment =
    val joined = a.parts.init ++ Seq(a.parts.last + b.parts.head) ++ b.parts.tail
    Fragment(joined.init :+ (joined.last + tail), a.args ++ b.args)
