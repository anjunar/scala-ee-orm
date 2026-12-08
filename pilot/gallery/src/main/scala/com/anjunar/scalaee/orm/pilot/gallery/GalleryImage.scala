package com.anjunar.scalaee.orm.pilot.gallery

import java.time.Instant
import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property}

// The pilot of phase 5 (pilot/README.md): the gallery of anjunar-stack on Scala EE ORM. A copy, the application stays
// as it is; original/ holds the files it comes from, gallery.patch the difference.

/** The stand-in of the application's `AbstractEntity` (a mapped superclass): the tenant (`@TenantId` there) is the
  * ORM's own column of a `@TenantScoped` aggregate (8.1); `created` and `modified` as Hibernate's timestamps.
  */
@TenantScoped
abstract class AbstractEntity extends Root:
  @Generated val created = Property(Instant.EPOCH)
  val modified           = Property(Instant.EPOCH)

/** The stand-in of the media feature's `Media`: what the gallery reads of it (another bounded context, 1.2). */
final class Media extends AbstractEntity:
  val name        = Property("")
  val contentType = Property("")
  val thumbnail   = Property(Ref.empty[Media])

/** An independently publishable picture, placed in a collection chosen by the site. */
@Table("Gallery#Image") @SchemaId("a21b7c09")
final class GalleryImage extends AbstractEntity:
  @SchemaId("9ab357c8") @Index val collection = Property("")
  @SchemaId("e4c9317b") @Localized val title  = Property("")
  @SchemaId("ad39e06b") val fields             = ListProperty[GalleryField]()
  @SchemaId("50d6a4e1") @Localized val alt    = Property("")
  @SchemaId("341fad8c") val position           = Property(0)
  @SchemaId("ad7b6ce2") val published          = Property(false)
  // Media are immutable and uploaded separately. Replacing a picture never mutates a shared medium.
  @SchemaId("edcf0927") @Column("image_id") val image = Property(Ref.empty[Media])

/** The JPQL and criteria queries of the application's `GalleryImage` object, as queries of 7. */
object GalleryImage:
  def countPublished(published: Boolean)(using s: Session): Long =
    s.query[GalleryImage].where(_.published === published).count

  def forMedia(id: UUID)(using s: Session): Seq[GalleryImage] =
    s.query[GalleryImage].where(i => i.image.get.get.id === id || i.image.get.get.thumbnail.get.get.id === id).list

  def referencesMedia(media: Media)(using s: Session): Boolean =
    s.query[GalleryImage].where(_.image.is(media)).exists

  /** Every published picture with when it last changed, for the sitemap's picture pages. */
  def publishedPages()(using s: Session): Seq[(UUID, Instant)] =
    s.query[GalleryImage].where(_.published === true).select(i => tuple(i.id.col, i.modified.col)).orderBy(_.id.asc).list

  def list(collection: String, drafts: Boolean)(using s: Session): Seq[GalleryImage] =
    var q = s.query[GalleryImage]
    Option(collection).map(_.trim).filter(_.nonEmpty).foreach(c => q = q.where(_.collection === c))
    if !drafts then q = q.where(_.published === true)
    q.orderBy(_.position.asc).orderBy(_.id.asc).list
