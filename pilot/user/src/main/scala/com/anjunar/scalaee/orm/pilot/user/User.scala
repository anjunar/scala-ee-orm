package com.anjunar.scalaee.orm.pilot.user

import java.time.LocalDateTime
import java.util.{Locale, UUID}

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.pilot.user.platform.{AbstractEntity, Media}
import com.anjunar.scalaee.property.{Property, SetProperty}

/** An account: the root of the aggregate that owns its profile, its addresses and, below them, its credentials (3.1).
  * The application's entity graphs (`User.list`, `User.full`) are gone: what is read is loaded on access (Q-O7).
  */
@Table("Core#User") @SchemaId("6cc275af")
final class User extends AbstractEntity:
  @SchemaId("6de5b56a") @Column(length = 80) val nickName = Property("")
  /** The nickname as it is compared: trimmed and lower-case; unique per site in the application
    * (`uq_user_tenant_nick_name_key`), which the ORM cannot declare yet (A-O4, F-UP6).
    */
  @SchemaId("6e2e6372") @Column(length = 80) @Unique val nickNameKey = Property("")
  @SchemaId("6fa75395") val image              = Property(Ref.empty[Media])
  @SchemaId("6fef4392") val info               = Property(Option.empty[UserInfo])
  @SchemaId("70a39755") val address            = Property(Option.empty[Address])
  @SchemaId("7216b338") val emails             = SetProperty[EMail]()
  /** Business memberships that grant no sign-in rights; the application's join table `Core#UserMembership` (WP11). */
  @SchemaId("673d43a2") @JoinTable("Core#UserMembership", ownerColumn = "user_id", targetColumn = "role_id")
  val membershipRoles = SetProperty[Ref[Role]]()
  @SchemaId("7241b606") val locked             = Property(false)

  /** The application's `@PrePersist @PreUpdate keyNickName`, a `BeforeSave` since 1.1 (WP14, A-O5, F-UP5). */
  override def beforeSave(inserting: Boolean): Unit =
    super.beforeSave(inserting)
    nickNameKey.set(User.nickNameKey(nickName.get))

object User:
  /** Accounts that never confirmed their registration before `cutoff`, in id order after `after`. The application's
    * JPQL walks the credentials' roles and the empty membership set: paths of the query language since WP11. Its test
    * of the credential's type is not one (F-UP9), so that part stays a condition in SQL on the root's alias; it no
    * longer asks the same credential for both, a wider candidate set that `RegistrationRetention` narrows (one credential).
    */
  def expiredRegistrationIds(cutoff: LocalDateTime, after: Option[UUID], limit: Int)(using s: Session): Vector[UUID] =
    var q = s.query[User]
      .where(u => u.created <= cutoff && u.locked === false && u.membershipRoles.hasNone &&
        exists(u.emails.each.credentials.each.roles.each.get.name === UserAdministration.Guest))
      .withPred(raw(sql"""exists (select 1 from "Core#Email" e join "Core#Credential" c on c.e_mail_id = e.id
            where e.user_id = r.id and c.dtype in ('PasswordCredential', 'WebAuthnCredential'))"""))
    after.foreach(a => q = q.where(_.id > a))
    q.select(_.id.col).orderBy(_.id.asc).limit(limit).list

  def countLocked(locked: Boolean)(using s: Session): Long = s.query[User].where(_.locked === locked).count

  /** Active accounts with a credential that grants `role`. */
  def activeAdministrators(role: String)(using s: Session): Long =
    s.query[User].where(u => u.locked === false && exists(u.emails.each.credentials.each.roles.each.get.name === role)).count

  def imageOwners(mediaId: UUID)(using s: Session): Vector[User] =
    s.query[User].where(u => u.image.get.get.id === mediaId || u.image.get.get.thumbnail.get.get.id === mediaId).list

  def referencesMedia(media: Media)(using s: Session): Boolean = s.query[User].where(_.image.is(media)).exists

  def nickNameKey(value: String): String = Option(value).map(_.trim.toLowerCase(Locale.ROOT)).getOrElse("")

  /** The account with this nickname, whatever its case. The application compares `lower(trim(nick_name))`; the query
    * language has `lower` but no `trim` (F-UP9), and the stored key is the same value, indexed.
    */
  def findByNickName(value: String)(using s: Session): Option[User] =
    s.query[User].where(_.nickNameKey === nickNameKey(value)).limit(1).option

  /** Whether another account than `except` already uses this nickname, whatever its case. The application sets
    * `FlushModeType.COMMIT` so that its own pending change is not flushed first; the ORM never flushes behind a query.
    */
  def nickNameTaken(value: String, except: Option[User] = None)(using s: Session): Boolean =
    val other = except.map(_.id.get).getOrElse(new UUID(0L, 0L))
    s.query[User].where(u => u.nickNameKey === nickNameKey(value) && u.id =!= other).exists
