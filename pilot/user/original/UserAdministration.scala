package com.anjunar.stack.user

import java.lang.{Long as JavaLong}
import jakarta.persistence.{EntityManager, LockModeType}
import scala.jdk.CollectionConverters.*

/**
 * What an administrator may do to another account. Every change ends the account's running sessions
 * (their principal carries a snapshot of the roles), and the site never loses its last active administrator.
 */
object UserAdministration {

  val Administrator = "Administrator"
  val Member = "User"
  val Guest = "Guest"
  val Newsletter = "Newsletter"

  enum Status {
    case Active,
      Unconfirmed,
      NewsletterOnly,
      Locked
  }

  def credentials(user: User): Seq[Credential] = user.emails.asScala.toSeq.flatMap(_.credentials.asScala)

  def roleNames(user: User): Seq[String] =
    (credentials(user).flatMap(_.roles.asScala.map(_.name)) ++ user.membershipRoles.asScala.map(_.name)).distinct.sorted

  def isAdministrator(user: User): Boolean = credentials(user).exists(_.roles.asScala.exists(_.name == Administrator))

  def status(user: User): Status =
    if (user.locked)
      Status.Locked
    else if (credentials(user).isEmpty)
      Status.NewsletterOnly
    else if (credentials(user).flatMap(_.roles.asScala.map(_.name)).forall(_ == Guest))
      Status.Unconfirmed
    else
      Status.Active

  /** How the account signs in, e.g. Password, Passkey, Twitch. */
  def signInMethods(user: User): Seq[String] =
    credentials(user)
      .map {
        case _: PasswordCredential =>
          "Password"
        case _: WebAuthnCredential =>
          "Passkey"
        case _: TwitchCredential =>
          "Twitch"
        case credential =>
          credential.signInMethod
      }
      .distinct
      .sorted

  def activeAdministrators()(using entityManager: EntityManager): Long = User.activeAdministrators(Administrator)

  /** Why the acting administrator may not take this account's rights away, if anything forbids it. */
  def protectedFromDemotion(user: User, acting: User, lockForMutation: Boolean = false)(using
    entityManager: EntityManager
  ): Option[String] =
    if (acting != null && acting.id == user.id)
      Some("You cannot take away your own administrator rights or lock yourself out")
    else if (isAdministrator(user) && !user.locked) {
      // Every demotion/lock/delete of an administrator locks the same tenant role row.
      // The count is then evaluated after any concurrent change has committed.
      if (lockForMutation)
        entityManager.lock(Role.query("name" -> Administrator), LockModeType.PESSIMISTIC_WRITE)
      if (activeAdministrators() <= 1)
        Some("The last active administrator must stay")
      else
        None
    } else
      None

  def grantAdministrator(user: User)(using em: EntityManager): Unit = {
    em.lock(user, LockModeType.PESSIMISTIC_WRITE)
    val role = Role.query("name" -> Administrator)
    credentials(user).foreach(_.roles.add(role))
    endSessions(user)
  }

  def revokeAdministrator(user: User)(using EntityManager): Unit = {
    val member = Role.query("name" -> Member)
    credentials(user).foreach { credential =>
      credential.roles.removeIf(_.name == Administrator)
      if (credential.roles.isEmpty)
        credential.roles.add(member)
    }
    endSessions(user)
  }

  /** Confirms an account whose owner never entered the email code, as the confirmation flow would. */
  def confirm(user: User)(using em: EntityManager): Unit = {
    em.lock(user, LockModeType.PESSIMISTIC_WRITE)
    val member = Role.query("name" -> Member)
    credentials(user).foreach { credential =>
      credential.roles.removeIf(_.name == Guest)
      credential.roles.add(member)
    }
    endSessions(user)
  }

  def lock(user: User): Unit = {
    user.locked = true
    endSessions(user)
  }

  def unlock(user: User): Unit = user.locked = false

  private def endSessions(user: User): Unit = credentials(user).foreach(credential =>
    credential.authenticationVersion += 1
  )

}
