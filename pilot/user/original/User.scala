package com.anjunar.stack.user

import com.anjunar.json.mapper.schema.{EntitySchema, SchemaProvider}
import jakarta.persistence.UniqueConstraint
import jakarta.persistence.Cacheable
import jakarta.persistence.NamedEntityGraphs
import jakarta.persistence.NamedEntityGraph
import jakarta.persistence.NamedAttributeNode
import jakarta.persistence.ManyToOne
import jakarta.persistence.CascadeType
import jakarta.persistence.FetchType
import jakarta.persistence.OneToOne
import jakarta.persistence.OneToMany
import jakarta.persistence.ManyToMany
import jakarta.persistence.JoinColumn
import jakarta.persistence.PrePersist
import jakarta.persistence.PreUpdate
import jakarta.persistence.EntityManager
import jakarta.persistence.FlushModeType
import jakarta.persistence.NoResultException
import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import com.anjunar.stack.media.Media
import com.anjunar.stack.platform.entity.{AbstractEntity, AbstractEntitySchema}
import com.anjunar.json.mapper.provider.{EntityProvider, OwnerProvider}
import com.anjunar.json.mapper.schema.property.Property
import com.anjunar.stack.platform.RuntimeContext
import com.anjunar.stack.user.User.Schema
import com.anjunar.stack.platform.hibernate.RepositoryContext
import jakarta.persistence.*
import jakarta.validation.constraints.{NotBlank, Size}
import org.hibernate.annotations.CacheConcurrencyStrategy
import java.util
import java.time.LocalDateTime
import scala.jdk.CollectionConverters.*
import java.lang.{Boolean as JavaBoolean, Long as JavaLong}
import org.hibernate.annotations.Cache
import jakarta.json.bind.annotation.JsonbProperty
import scala.compiletime.uninitialized

@Entity
@SchemaId("6cc275af")
@Table(
  name = "Core#User",
  uniqueConstraints = Array(
    new UniqueConstraint(name = "uq_user_tenant_nick_name_key", columnNames = Array("tenant", "nick_name_key"))
  )
)
@Cacheable
@Cache(usage = CacheConcurrencyStrategy.READ_WRITE)
@NamedEntityGraphs(value =
  Array(
    new NamedEntityGraph(
      name = "User.list",
      attributeNodes = Array(
        new NamedAttributeNode("id"),
        new NamedAttributeNode("nickName"),
        new NamedAttributeNode("image"),
        new NamedAttributeNode("info")
      )
    ),
    new NamedEntityGraph(
      name = "User.full",
      attributeNodes = Array(
        new NamedAttributeNode("id"),
        new NamedAttributeNode("nickName"),
        new NamedAttributeNode("image"),
        new NamedAttributeNode("info"),
        new NamedAttributeNode("address"),
        new NamedAttributeNode("emails")
      )
    )
  )
)
class User extends AbstractEntity, OwnerProvider {

  @JsonbProperty
  @NotBlank
  @Size(min = 2, max = 80)
  @Column(name = "nick_name", nullable = false, length = 80)
  @SchemaId("6de5b56a")
  var nickName: String = uninitialized

  /**
   * The nickname as it is compared: trimmed and lower-case. Unique per site, so nobody can pose as somebody else by
   * case or spaces alone. Not in the public schema.
   */
  @Column(name = "nick_name_key", length = 80)
  @SchemaId("6e2e6372")
  var nickNameKey: String = uninitialized

  @ManyToOne(cascade = Array(CascadeType.ALL), fetch = FetchType.LAZY, targetEntity = classOf[Media])
  @SchemaId("6fa75395")
  @JsonbProperty
  var image: Media = uninitialized

  @OneToOne(cascade = Array(CascadeType.ALL), fetch = FetchType.LAZY, targetEntity = classOf[UserInfo])
  @SchemaId("6fef4392")
  @JsonbProperty
  var info: UserInfo = uninitialized

  @OneToOne(cascade = Array(CascadeType.ALL), fetch = FetchType.LAZY, targetEntity = classOf[Address])
  @SchemaId("70a39755")
  @JsonbProperty
  var address: Address = uninitialized

  @OneToMany(cascade = Array(CascadeType.ALL), orphanRemoval = true, mappedBy = "user", targetEntity = classOf[EMail])
  @SchemaId("7216b338")
  @JsonbProperty
  val emails: util.Set[EMail] = new util.HashSet[EMail]()

  /** Business memberships that grant no sign-in rights; currently only the Newsletter role. */
  @ManyToMany(targetEntity = classOf[Role])
  @JoinTable(
    name = "Core#UserMembership",
    joinColumns = Array(new JoinColumn(name = "user_id")),
    inverseJoinColumns = Array(new JoinColumn(name = "role_id"))
  )
  @SchemaId("673d43a2")
  val membershipRoles: util.Set[Role] = new util.HashSet[Role]()

  /** Set by an administrator: the account cannot sign in and its running sessions end. Not in the public schema. */
  @Column(nullable = false)
  @SchemaId("7241b606")
  var locked: Boolean = false

  override def owner(): EntityProvider = this

  @PrePersist
  @PreUpdate
  def keyNickName(): Unit = nickNameKey = User.nickNameKey(nickName)

}

object User extends RepositoryContext[User] with SchemaProvider[Schema] {

  private[user] def expiredRegistrationIds(cutoff: LocalDateTime, after: util.UUID, limit: Int)(using
    em: EntityManager
  ): Seq[util.UUID] = {
    val continuation =
      if (after == null)
        ""
      else
        " and account.id > :after"
    val query = em
      .createQuery(
        "select distinct account.id from User account join account.emails email join email.credentials credential " +
          "join credential.roles role where account.created <= :cutoff and account.locked = false " +
          "and account.membershipRoles is empty and role.name = :guest " +
          "and type(credential) in (PasswordCredential, WebAuthnCredential)" + continuation + " order by account.id",
        classOf[util.UUID]
      )
      .setParameter("cutoff", cutoff)
      .setParameter("guest", UserAdministration.Guest)
      .setMaxResults(limit)
    if (after != null)
      query.setParameter("after", after)
    query.getResultList.asScala.toVector
  }

  def countLocked(locked: Boolean)(using entityManager: EntityManager): Long = entityManager
    .createQuery("select count(account) from User account where account.locked = :locked", classOf[JavaLong])
    .setParameter("locked", locked)
    .getSingleResult
    .longValue()

  def storedViews(userId: util.UUID)(using em: EntityManager): util.List[User.View] =
    em.createQuery("select v from UserView v where v.user.id = :userId", classOf[User.View])
      .setParameter("userId", userId)
      .getResultList
  def releaseVisibility(user: User)(using entityManager: EntityManager): Unit = {
    ManagedProperty.removeSharedUser(user)
    storedViews(user.id).forEach(entityManager.remove(_))
  }
  def activeAdministrators(role: String)(using entityManager: EntityManager): Long = entityManager
    .createQuery(
      "select count(distinct email.user) from Credential credential join credential.email email join credential.roles role " +
        "where role.name = :role and email.user.locked = false",
      classOf[JavaLong]
    )
    .setParameter("role", role)
    .getSingleResult
    .longValue()

  def imageOwners(mediaId: util.UUID)(using entityManager: EntityManager): Seq[User] =
    entityManager
      .createQuery(
        "select distinct owner from User owner " + "join owner.image image left join image.thumbnail thumbnail " +
          "where image.id = :mediaId or thumbnail.id = :mediaId",
        classOf[User]
      )
      .setParameter("mediaId", mediaId)
      .getResultList
      .asScala
      .toSeq

  def referencesMedia(media: Media)(using em: EntityManager): Boolean =
    em.createQuery("select count(user) from User user where user.image = :media", classOf[JavaLong])
      .setParameter("media", media)
      .getSingleResult
      .longValue() > 0

  def nickNameKey(value: String): String = Option(value).map(_.trim.toLowerCase(util.Locale.ROOT)).getOrElse("")

  /** The account with this nickname, whatever its case. */
  def findByNickName(value: String)(using entityManager: EntityManager): Option[User] =
    entityManager
      .createQuery("select user from User user where lower(trim(user.nickName)) = :key", classOf[User])
      .setParameter("key", nickNameKey(value))
      .setFlushMode(FlushModeType.COMMIT)
      .setMaxResults(1)
      .getResultList
      .asScala
      .headOption

  /** Whether another account than `except` already uses this nickname, whatever its case. */
  def nickNameTaken(value: String, except: User = null)(using entityManager: EntityManager): Boolean =
    entityManager
      .createQuery(
        "select count(user) from User user where lower(trim(user.nickName)) = :key and user.id <> :except",
        classOf[JavaLong]
      )
      .setParameter("key", nickNameKey(value))
      .setParameter("except", Option(except).map(_.id).getOrElse(new util.UUID(0L, 0L)))
      // Checked before the change is flushed; the unique key would reject it at flush time otherwise.
      .setFlushMode(FlushModeType.COMMIT)
      .getSingleResult
      .longValue() > 0

  class Schema extends AbstractEntitySchema[User](RuntimeContext.entityManager()) {
    @JsonbProperty
    val nickName: Property[User, String] = property(_.nickName, classOf[ManagedRule[User]])
    @JsonbProperty
    val image: Property[User, Media] = property(_.image, classOf[ManagedRule[User]])
    @JsonbProperty
    val info: Property[User, UserInfo] = property(_.info, classOf[OwnerRule[User]])
    @JsonbProperty
    val address: Property[User, Address] = property(_.address, classOf[OwnerRule[User]])
    @JsonbProperty
    val emails: Property[User, util.Set[EMail]] = property(_.emails, classOf[PrivateOwnerRule[User]])
  }

  @Entity(name = "UserView")
  @SchemaId("72b35b42")
  class View extends EntityView

  def findViewByUser(user: User): EntityView = {
    if (user == null || user.id == null) {
      null
    } else {
      findViewByUserId(user.id)
    }
  }

  def findViewByUserId(userId: util.UUID): EntityView = {
    val entityManager = RuntimeContext.entityManager()

    try {
      entityManager
        .createQuery(
          "select distinct v from UserView v " + "left join fetch v.properties p " + "left join fetch p.users " +
            "where v.user.id = :userId",
          classOf[View]
        )
        .setHint("org.hibernate.cacheable", JavaBoolean.TRUE)
        .setHint("org.hibernate.cacheRegion", "core.userView.byUserId")
        .setParameter("userId", userId)
        .getSingleResult
    } catch {
      case _: NoResultException =>
        null
    }
  }

}
