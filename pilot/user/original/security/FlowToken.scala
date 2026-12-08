package com.anjunar.stack.user.security

import jakarta.persistence.Index
import jakarta.persistence.Enumerated
import jakarta.persistence.EnumType
import jakarta.persistence.ManyToOne
import jakarta.persistence.FetchType
import com.anjunar.stack.user.User
import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import com.anjunar.stack.platform.entity.AbstractEntity
import com.anjunar.stack.platform.hibernate.RepositoryContext
import com.anjunar.stack.user.Credential
import jakarta.persistence.*
import java.time.LocalDateTime
import java.util
import scala.jdk.CollectionConverters.*
import jakarta.persistence.EntityManager

/** A persisted flow secret. Only its SHA-256 hash is stored; it can be redeemed once until it expires. */
@Entity
@SchemaId("7437d227")
@Table(
  name = "Security#FlowToken",
  indexes = Array(
    new Index(name = "idx_flow_token_secret", columnList = "purpose, secret_hash"),
    new Index(name = "idx_flow_token_credential", columnList = "credential_id, purpose")
  )
)
class FlowToken extends AbstractEntity {

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 40)
  @SchemaId("747a4760")
  var purpose: FlowPurpose = null

  @ManyToOne(optional = false, fetch = FetchType.LAZY)
  @SchemaId("74eabe60")
  var credential: Credential = null

  @Column(name = "secret_hash", nullable = false, length = 64)
  @SchemaId("75777e7c")
  var secretHash: String = ""

  @Column(nullable = false)
  @SchemaId("75e6dc88")
  var expiresAt: LocalDateTime = null

  @SchemaId("77045f5a")
  var usedAt: LocalDateTime = null

}

object FlowToken extends RepositoryContext[FlowToken] {
  def expiredConfirmationIds(now: LocalDateTime, maximum: Int)(using em: EntityManager): util.List[util.UUID] =
    em.createQuery(
        "select t.id from FlowToken t where t.purpose = :purpose and t.expiresAt <= :now order by t.expiresAt",
        classOf[util.UUID]
      )
      .setParameter("purpose", FlowPurpose.EmailConfirmation)
      .setParameter("now", now)
      .setMaxResults(maximum)
      .getResultList

  def removeExpiredConfirmations(now: LocalDateTime, maximum: Int)(using em: EntityManager): Int = {
    val ids = expiredConfirmationIds(now, maximum)
    if (ids.isEmpty)
      0
    else
      em.createQuery("delete from FlowToken t where t.id in :ids").setParameter("ids", ids).executeUpdate()
  }

  def removeForCredentials(credentials: Seq[Credential])(using em: EntityManager): Unit =
    if (credentials.nonEmpty)
      em.createQuery("delete from FlowToken token where token.credential in :credentials")
        .setParameter("credentials", credentials.asJava)
        .executeUpdate()
  def removeForUser(user: User)(using em: EntityManager): Unit = em
    .createQuery(
      "delete from FlowToken token where token.credential in " +
        "(select credential from Credential credential join credential.email email where email.user = :user)"
    )
    .setParameter("user", user)
    .executeUpdate()

  /** Redeems a bearer secret such as a reset link and answers whose it was. */
  def redeem(purpose: FlowPurpose, secret: String, now: LocalDateTime)(using
    entityManager: EntityManager
  ): Option[Credential] = open(
    "select t from FlowToken t join fetch t.credential c join fetch c.email where t.purpose = :purpose and t.secretHash = :hash",
    purpose,
    secret,
    now,
    Map.empty
  ).map(_.credential)

  /** Redeems a secret that only counts for the given credential, such as a confirmation code. */
  def redeem(purpose: FlowPurpose, credential: Credential, secret: String, now: LocalDateTime)(using
    entityManager: EntityManager
  ): Boolean =
    open(
      "select t from FlowToken t where t.purpose = :purpose and t.secretHash = :hash and t.credential = :credential",
      purpose,
      secret,
      now,
      Map("credential" -> credential)
    ).nonEmpty

  def revoke(purpose: FlowPurpose, credential: Credential, now: LocalDateTime = LocalDateTime.now())(using
    entityManager: EntityManager
  ): Unit = entityManager
    .createQuery(
      "update FlowToken t set t.usedAt = :now where t.purpose = :purpose and t.credential = :credential and t.usedAt is null"
    )
    .setParameter("now", now)
    .setParameter("purpose", purpose)
    .setParameter("credential", credential)
    .executeUpdate()

  private def open(
    jpql: String,
    purpose: FlowPurpose,
    secret: String,
    now: LocalDateTime,
    parameters: Map[String, AnyRef]
  )(using entityManager: EntityManager): Option[FlowToken] = {
    if (Option(secret).forall(_.trim.isEmpty))
      return None
    val query = entityManager
      .createQuery(s"$jpql and t.usedAt is null and t.expiresAt > :now", classOf[FlowToken])
      .setParameter("purpose", purpose)
      .setParameter("hash", FlowSecrets.hash(secret))
      .setParameter("now", now)
    parameters.foreach { case (name, value) =>
      query.setParameter(name, value)
    }
    query
      .getResultList
      .asScala
      .headOption
      .filter { token =>
        entityManager
          .createQuery("update FlowToken t set t.usedAt = :now where t.id = :id and t.usedAt is null")
          .setParameter("now", now)
          .setParameter("id", token.id)
          .executeUpdate() == 1
      }
  }

  def currentByHash(purpose: FlowPurpose, hash: String, now: LocalDateTime)(using em: EntityManager): Boolean =
    em.createQuery(
        "select t from FlowToken t where t.purpose = :purpose and t.secretHash = :hash " +
          "and t.usedAt is null and t.expiresAt > :now",
        classOf[FlowToken]
      )
      .setParameter("purpose", purpose)
      .setParameter("hash", hash)
      .setParameter("now", now)
      .setMaxResults(1)
      .getResultList
      .asScala
      .nonEmpty

  /** Short confirmation codes can collide, so an outbox message must also match its recipient. */
  def confirmationForRecipient(hash: String, recipient: String, now: LocalDateTime, credential: Option[util.UUID])(using
    em: EntityManager
  ): Boolean = {
    val scope =
      if (credential.nonEmpty)
        " and t.credential.id = :credential"
      else
        ""
    val query = em
      .createQuery(
        "select t.id from FlowToken t where t.purpose = :purpose and t.secretHash = :hash " +
          "and lower(t.credential.email.value) = :recipient and t.usedAt is null and t.expiresAt > :now" + scope,
        classOf[util.UUID]
      )
      .setParameter("purpose", FlowPurpose.EmailConfirmation)
      .setParameter("hash", hash)
      .setParameter("recipient", com.anjunar.stack.user.EMail.canonical(recipient))
      .setParameter("now", now)
      .setMaxResults(1)
    credential.foreach(query.setParameter("credential", _))
    !query.getResultList.isEmpty
  }
}
