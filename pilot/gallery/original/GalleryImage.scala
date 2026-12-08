package com.anjunar.stack.gallery

import jakarta.persistence.Index
import jakarta.persistence.NamedEntityGraph
import jakarta.persistence.NamedAttributeNode
import jakarta.persistence.NamedSubgraph
import jakarta.persistence.OneToMany
import jakarta.persistence.CascadeType
import jakarta.persistence.OrderBy
import jakarta.persistence.ManyToOne
import jakarta.persistence.FetchType
import jakarta.persistence.JoinColumn
import jakarta.persistence.EntityManager
import java.lang.{Long as JavaLong}
import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import com.anjunar.hibernatei18n.annotation.{Localized, Translation}
import com.anjunar.json.mapper.schema.SchemaProvider
import com.anjunar.stack.media.Media
import com.anjunar.stack.platform.RuntimeContext
import com.anjunar.stack.platform.entity.{AbstractEntity, AbstractEntitySchema}
import com.anjunar.stack.platform.hibernate.RepositoryContext
import com.anjunar.stack.user.AdministratorRule
import jakarta.persistence.*
import jakarta.validation.constraints.{Min, NotBlank, NotNull, Pattern, Size}
import scala.jdk.CollectionConverters.*
import java.time.LocalDateTime
import java.util
import jakarta.json.bind.annotation.JsonbProperty
import jakarta.validation.Valid

/** An independently publishable picture, placed in a collection chosen by the site. */
@Entity
@ValidGalleryImage
@Localized(defaultLocale = "de", fallbackLocale = "en")
@SchemaId("a21b7c09")
@Table(
  name = "Gallery#Image",
  indexes = Array(new Index(name = "ix_gallery_collection", columnList = "tenant,collection,position"))
)
@NamedEntityGraph(
  name = "GalleryImage.view",
  attributeNodes = Array(
    new NamedAttributeNode("id"),
    new NamedAttributeNode("version"),
    new NamedAttributeNode("collection"),
    new NamedAttributeNode("title"),
    new NamedAttributeNode("fields"),
    new NamedAttributeNode("alt"),
    new NamedAttributeNode("position"),
    new NamedAttributeNode("published"),
    new NamedAttributeNode(value = "image", subgraph = "image")
  ),
  subgraphs = Array(
    new NamedSubgraph(
      name = "image",
      `type` = classOf[Media],
      attributeNodes = Array(
        new NamedAttributeNode("id"),
        new NamedAttributeNode("name"),
        new NamedAttributeNode("contentType")
      )
    )
  )
)
class GalleryImage extends AbstractEntity {
  @JsonbProperty
  @NotBlank
  @Size(max = 80)
  @Pattern(regexp = "^[a-z0-9]+(-[a-z0-9]+)*$")
  @Column(nullable = false, length = 80)
  @SchemaId("9ab357c8")
  var collection: String = ""

  @JsonbProperty
  @Translation
  @SchemaId("e4c9317b")
  @NotBlank
  @Size(max = 160)
  var title: String = null

  @JsonbProperty
  @Size(max = 50)
  @Valid
  @OneToMany(mappedBy = "owner", cascade = Array(CascadeType.ALL), orphanRemoval = true)
  @OrderBy("position")
  @SchemaId("ad39e06b")
  val fields: util.List[GalleryField] = new util.ArrayList[GalleryField]()

  @JsonbProperty
  @Translation
  @SchemaId("50d6a4e1")
  @NotBlank
  @Size(max = 500)
  var alt: String = null

  @JsonbProperty
  @Min(0)
  @Column(nullable = false)
  @SchemaId("341fad8c")
  var position: Int = 0

  @JsonbProperty
  @Column(nullable = false)
  @SchemaId("ad7b6ce2")
  var published: Boolean = false

  // Media are immutable and uploaded separately. Replacing a picture never mutates a shared medium.
  @JsonbProperty
  @NotNull
  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(name = "image_id", nullable = false)
  @SchemaId("edcf0927")
  var image: Media = null
}

object GalleryImage extends RepositoryContext[GalleryImage] with SchemaProvider[GalleryImage.Schema] {

  def countPublished(published: Boolean)(using entityManager: EntityManager): Long = entityManager
    .createQuery("select count(value) from GalleryImage value where value.published = :published", classOf[JavaLong])
    .setParameter("published", published)
    .getSingleResult
    .longValue()

  def forMedia(id: util.UUID)(using em: EntityManager): Seq[GalleryImage] =
    em.createQuery(
        "select item from GalleryImage item join item.image image left join image.thumbnail thumbnail " +
          "where image.id = :id or thumbnail.id = :id",
        classOf[GalleryImage]
      )
      .setParameter("id", id)
      .getResultList
      .asScala
      .toSeq

  def referencesMedia(media: Media)(using em: EntityManager): Boolean =
    em.createQuery("select count(value) from GalleryImage value where value.image = :media", classOf[JavaLong])
      .setParameter("media", media)
      .getSingleResult
      .longValue() > 0

  /** Every published picture with when it last changed, for the sitemap's picture pages. */
  def publishedPages()(using em: EntityManager): Seq[(util.UUID, LocalDateTime)] = em
    .createQuery(
      "select image.id, image.modified from GalleryImage image where image.published = true order by image.id",
      classOf[Array[Object]]
    )
    .getResultList
    .asScala
    .toSeq
    .map(row => (row(0).asInstanceOf[util.UUID], row(1).asInstanceOf[LocalDateTime]))

  def list(entityManager: EntityManager, collection: String, drafts: Boolean): Seq[GalleryImage] = {
    val builder = entityManager.getCriteriaBuilder
    val query = builder.createQuery(classOf[GalleryImage])
    val root = query.from(classOf[GalleryImage])
    val conditions =
      Seq(
        Option(collection)
          .map(_.trim)
          .filter(_.nonEmpty)
          .map(value => builder.equal(root.get(GalleryImage.schema.collection), value)),
        Option.when(!drafts)(builder.equal(root.get(GalleryImage.schema.published), true))
      ).flatten
    query
      .select(root)
      .where(conditions*)
      .orderBy(
        builder.asc(root.get(GalleryImage.schema.position)),
        builder.asc(root.get[util.UUID](GalleryImage.schema.id.name))
      )
    entityManager.createQuery(query).getResultList.asScala.toSeq
  }

  class Schema extends AbstractEntitySchema[GalleryImage](RuntimeContext.entityManager()) {
    val collection = reference(_.collection, classOf[AdministratorRule[GalleryImage]])
    val title = property(_.title, classOf[AdministratorRule[GalleryImage]])
    val fields = this.list(_.fields, classOf[AdministratorRule[GalleryImage]])
    val alt = property(_.alt, classOf[AdministratorRule[GalleryImage]])
    val position = reference(_.position, classOf[AdministratorRule[GalleryImage]])
    val published = reference(_.published, classOf[AdministratorRule[GalleryImage]])
    val image = reference(_.image, classOf[AdministratorRule[GalleryImage]])
  }
}
