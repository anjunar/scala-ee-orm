package com.anjunar.scalaee.orm.pilot.user

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.pilot.user.platform.Saving

/** What an administrator may do to another account. Every change ends the account's running sessions (their principal
  * carries a snapshot of the roles), and the site never loses its last active administrator.

  */

object UserAdministration:
  val Administrator = "Administrator"
  val Member        = "User"
  val Guest         = "Guest"
  val Newsletter    = "Newsletter"

  enum Status:
    case Active, Unconfirmed, NewsletterOnly, Locked

  def credentials(user: User): Seq[Credential] = user.emails.iterator.flatMap(_.credentials.iterator).toSeq

  /** The roles' names, through the session: a reference made from an id here (`grantAdministrator`) is bound to none. */
  private def names(roles: Iterable[Ref[Role]])(using s: Session): Seq[String] = roles.iterator.map(r => s.get[Role](r.id.get).name.get).toSeq

  def roleNames(user: User)(using Session): Seq[String] =
    names(credentials(user).flatMap(_.roles.iterator) ++ user.membershipRoles.iterator).distinct.sorted

  def isAdministrator(user: User)(using Session): Boolean =
    credentials(user).exists(c => names(c.roles.iterator.toSeq).contains(Administrator))

  def status(user: User)(using Session): Status =
    if user.locked.get then Status.Locked
    else if credentials(user).isEmpty then Status.NewsletterOnly
    else if names(credentials(user).flatMap(_.roles.iterator)).forall(_ == Guest) then Status.Unconfirmed
    else Status.Active

  /** How the account signs in, e.g. Password, Passkey, Twitch. */
  def signInMethods(user: User): Seq[String] =
    credentials(user).map {
      case _: PasswordCredential => "Password"
      case _: WebAuthnCredential => "Passkey"
      case _: TwitchCredential   => "Twitch"
      case credential            => credential.signInMethod()
    }.distinct.sorted

  def activeAdministrators()(using Session): Long = User.activeAdministrators(Administrator)

  /** Why the acting administrator may not take this account's rights away, if anything forbids it. */
  def protectedFromDemotion(user: User, acting: Option[User], lockForMutation: Boolean = false)(using s: Session): Option[String] =
    if acting.exists(_.id.get == user.id.get) then Some("You cannot take away your own administrator rights or lock yourself out")
    else if isAdministrator(user) && !user.locked.get then
      // Every demotion, lock or delete of an administrator locks the same role row; the count is then evaluated after
      // any concurrent change has committed. A query cannot lock (A-O8, F-UP10): find the row, then a locking load.
      if lockForMutation then s.get[Role](Role.named(Administrator).id.get, lock = true)
      if activeAdministrators() <= 1 then Some("The last active administrator must stay") else None
    else None

  def grantAdministrator(user: User)(using s: Session): Unit =
    s.get[User](user.id.get, lock = true)
    val role = Ref[Role](Role.named(Administrator).id.get)
    credentials(user).foreach(_.roles.add(role))
    endSessions(user)

  def revokeAdministrator(user: User)(using s: Session): Unit =
    val admin  = Ref[Role](Role.named(Administrator).id.get)
    val member = Ref[Role](Role.named(Member).id.get)
    credentials(user).foreach { credential =>
      credential.roles.remove(admin)
      if credential.roles.isEmpty then credential.roles.add(member)
    }
    endSessions(user)

  /** Confirms an account whose owner never entered the e-mail code, as the confirmation flow would. */
  def confirm(user: User)(using s: Session): Unit =
    s.get[User](user.id.get, lock = true)
    val guest  = Ref[Role](Role.named(Guest).id.get)
    val member = Ref[Role](Role.named(Member).id.get)
    credentials(user).foreach { credential =>
      credential.roles.remove(guest)
      credential.roles.add(member)
    }
    endSessions(user)

  def lock(user: User): Unit =
    user.locked.set(true)
    endSessions(user)

  def unlock(user: User): Unit = user.locked.set(false)

  private def endSessions(user: User): Unit =
    credentials(user).foreach(c => c.authenticationVersion.set(c.authenticationVersion.get + 1))
