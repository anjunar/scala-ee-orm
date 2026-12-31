package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.policy.OrmReferences
import com.anjunar.scalaee.property.{ListProperty, Property, SetProperty}
import com.anjunar.scalaee.property.policy.Policy
import com.anjunar.scalaee.property.policy.testkit.KitCaller
import com.anjunar.scalaee.property.resolution.PropertyResolver
import com.anjunar.scalaee.reflection.{ClassDescriptor, Reflection}

// Spaces of a tenant (docs/ARCHITECTURE.md 8.1.1, docs/spaces/report.md): a site's members, who are the tenant's, and
// what each of their areas holds, which is a space's.

/** What an application's base class of such roots looks like. */
@TenantScoped @SpaceScoped
abstract class SpaceRoot extends Root

/** A root of the tenant, without a space: its id is what a space is named by. */
@Table("sp_member") @TenantScoped
final class SpMember extends Root:
  val name     = Property("")
  val favorite = Property(Ref.empty[SpPage])     // from a table without a space to one with it

@Table("sp_tag")
final class SpTag extends SpaceRoot:
  val name = Property("")

@Table("sp_page")
final class SpPage extends SpaceRoot:
  @Unique val slug              = Property("")
  @UniqueAcrossSpaces val alias = Property(Option.empty[String])
  @Localized val title          = Property("")
  val parent                    = Property(Ref.empty[SpPage])
  val author                    = Property(Ref.empty[SpMember])
  val views                     = Property(0)
  val body                      = Property(Deferred.of(""))
  val cover                     = Property(Option.empty[SpCover])
  val blocks                    = ListProperty[SpBlock]()
  val tags                      = SetProperty[Ref[SpTag]]()
  val related                   = ListProperty[Ref[SpPage]]()
  val readers                   = SetProperty[Ref[SpMember]]()

@Table("sp_cover")
final class SpCover extends Entity:
  val picture = Property("")

@Table("sp_block")
final class SpBlock extends Entity:
  val text  = Property("")
  val notes = SetProperty[SpNote]()
  val tags  = SetProperty[Ref[SpTag]]()

@Table("sp_note")
final class SpNote extends Entity:
  val text = Property("")

/** A root of a space that goes with a root of the tenant, by a plain id. */
@Table("sp_visit")
final class SpVisit extends SpaceRoot:
  @References(classOf[SpMember], OnDelete.Cascade) val member = Property(Option.empty[UUID])

/** A root of nobody, and a tenant's that goes with it. */
@Table("sp_country")
final class SpCountry extends Root:
  val name = Property("")

@Table("sp_stay") @TenantScoped
final class SpStay extends Root:
  @References(classOf[SpCountry], OnDelete.Cascade) val country = Property(Option.empty[UUID])

/** A hierarchy in spaces. */
@Table("sp_entry") @Discriminator(column = "kind")
abstract class SpEntry extends SpaceRoot:
  val label = Property("")
final class SpText extends SpEntry:
  val text = Property("")
final class SpPicture extends SpEntry:
  val file = Property("")

/** An immutable aggregate in a space (2.0's `TableSource`). */
@com.anjunar.scalaee.reflection.annotation.reflect
final case class SpNews(id: UUID, version: Long, headline: String)

object SpNewsTable extends TableSource:
  def tableName: String                            = "sp_news"
  def model: ClassDescriptor[?]                    = Reflection.of[SpNews]
  override def isTenantScoped: Boolean             = true
  override def isSpaceScoped: Boolean              = true
  def columnDefinitions: Vector[ColumnDefinition]  = Vector(ColumnDefinition(Vector("headline")))
  def indexDefinitions: Vector[IndexDefinition]    = Vector(IndexDefinition(Vector(Vector("headline")), unique = true))

/** A remark on a page, which belongs to the page's author: a policy's owner path through a root of the space (PP4). */
@Table("sp_remark")
final class SpRemark extends SpaceRoot:
  val page = Property(Ref.empty[SpPage])
  val text = Property("")

/** Two roots of a space that refer to each other: an essay to its current edition, which it may lack, and to what a note of
  * it is about; an edition to its essay, always. And essays to each other.
  */
@Table("sp_essay")
final class SpEssay extends SpaceRoot:
  val current = Property(Ref.empty[SpEdition])
  val notes   = ListProperty[SpEssayNote]()
  val related = SetProperty[Ref[SpEssay]]()

@Table("sp_essay_note")
final class SpEssayNote extends Entity:
  val about = Property(Ref.empty[SpEdition])

@Table("sp_edition_of_essay")
final class SpEdition extends SpaceRoot:
  @Required val essay = Property(Ref.empty[SpEssay])

object SpacePolicy:
  import RowAccess.*
  val remarks = rules[SpRemark] { r =>
    ownedBy(r.page.get.get.author.get.id)
    readable(r.id); readable(r.version); readable(r.page); readable(r.text, owner)
  }
  def build(): Policy[KitCaller, UUID] = Policy.build(PropertyResolver(), RowAccess, OrmReferences)(remarks)

/** Refused: a space without a tenant, and a link whose own column takes the space's name. */
@SpaceScoped
final class BadSpaceAlone extends Root

final class BadSpaceLink extends SpaceRoot:
  @JoinTable("bad_space_link", ownerColumn = "space", targetColumn = "tag") val tags = SetProperty[Ref[SpTag]]()

/** `sp_old_…`: the same tables before they had a space, and after (the DDL manager, 14.6). */
@Table("sp_old_site") @TenantScoped @SchemaId("sp.site")
final class SpSiteV1 extends Root:
  @Unique val slug = Property("")
  val home         = Property(Ref.empty[SpSiteV1])
  @Column("site_id") val parts = ListProperty[SpPartV1]()
  @JoinTable("sp_old_link", ownerColumn = "site_id", targetColumn = "other_id") val links = SetProperty[Ref[SpSiteV1]]()

@Table("sp_old_part") @SchemaId("sp.part")
final class SpPartV1 extends Entity:
  val text = Property("")

@Table("sp_old_site") @SchemaId("sp.site")
final class SpSiteV2 extends SpaceRoot:
  @Unique val slug = Property("")
  val home         = Property(Ref.empty[SpSiteV2])
  @Column("site_id") val parts = ListProperty[SpPartV2]()
  @JoinTable("sp_old_link", ownerColumn = "site_id", targetColumn = "other_id") val links = SetProperty[Ref[SpSiteV2]]()

@Table("sp_old_part") @SchemaId("sp.part")
final class SpPartV2 extends Entity:
  val text = Property("")

/** The same once more, where the version before still writes rows (`@SpaceScoped(default)`). */
@Table("sp_old_site") @TenantScoped @SpaceScoped("00000000-0000-0000-0000-000000000000") @SchemaId("sp.site")
final class SpSiteV3 extends Root:
  @Unique val slug = Property("")
  val home         = Property(Ref.empty[SpSiteV3])
  @Column("site_id") val parts = ListProperty[SpPartV3]()
  @JoinTable("sp_old_link", ownerColumn = "site_id", targetColumn = "other_id") val links = SetProperty[Ref[SpSiteV3]]()

@Table("sp_old_part") @SchemaId("sp.part")
final class SpPartV3 extends Entity:
  val text = Property("")

/** A default that is no UUID. */
@Table("sp_wrong") @TenantScoped @SpaceScoped("site")
final class SpWrongDefault extends Root
