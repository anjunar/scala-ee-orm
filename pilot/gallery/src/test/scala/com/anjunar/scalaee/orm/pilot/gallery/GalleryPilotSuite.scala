package com.anjunar.scalaee.orm.pilot.gallery

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** The pilot (pilot/README.md) against the laboratory: the gallery's data and queries in two tenants and two locales. */
class GalleryPilotSuite extends munit.FunSuite:
  private val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
  private var source: JdbcSource = null
  private var db: Database       = null

  override def beforeAll(): Unit =
    val admin = new JdbcSource(server + "postgres?user=postgres")
    val c     = admin.lease()
    if c.query("select datname from pg_database where datname = 'orm_pilot'", Nil).isEmpty then
      c.query("create database orm_pilot", Nil)
    c.release(false)
    admin.close()
    source = new JdbcSource(server + "orm_pilot?user=postgres")
    // the application's @Localized(defaultLocale = "de", fallbackLocale = "en")
    db = new Database(source, locales = Seq("de", "en"))
    db.recreateSchema(Reflection.of[Media], Reflection.of[GalleryImage])

  override def afterAll(): Unit = source.close()

  private def sql(text: String, params: String*): Vector[String | Null] =
    val c = source.lease()
    try c.query(text, params) finally c.release(false)

  private def scope(tenant: String, locale: String = "de") = SessionScope(Some(tenant), Some(locale))

  /** A tenant's pictures: `n` in the collection `c`, the even ones published, each with a text, a boolean and a number field. */
  private def pictures(tenant: String, c: String, n: Int): (Media, Vector[UUID]) = db.sessionIn(scope(tenant)):
    val s     = Session.current
    val thumb = Media(); thumb.name.set("thumb.jpg"); thumb.contentType.set("image/jpeg"); s.save(thumb)
    val media = Media(); media.name.set("pic.jpg"); media.contentType.set("image/jpeg"); media.thumbnail.set(Ref.of(thumb)); s.save(media)
    val ids = (0 until n).map { i =>
      val g = GalleryImage()
      g.collection.set(c); g.title.set(s"Bild $i"); g.alt.set(s"Alt $i"); g.position.set(n - i); g.published.set(i % 2 == 0)
      g.image.set(Ref.of(media))
      val t = GalleryTextField(); t.key.set("artist"); t.label.set("Künstler"); t.value.set(Some("Ada"))
      val b = GalleryBooleanField(); b.key.set("framed"); b.label.set("Gerahmt"); b.value.set(i % 2 == 1)
      val x = GalleryNumberField(); x.key.set("width"); x.label.set("Breite"); x.value.set(Some(BigDecimal("40.5"))); x.unit.set(Some("cm"))
      g.fields.add(t); g.fields.add(b); g.fields.add(x)
      s.save(g)
      g.id.get
    }.toVector
    (media, ids)

  test("the application's queries, per tenant"):
    val (media, ids) = pictures("site-a", "summer", 4)
    pictures("site-b", "summer", 3)
    db.sessionIn(scope("site-a")):
      val s = Session.current
      assertEquals(GalleryImage.countPublished(true), 2L)
      assertEquals(GalleryImage.countPublished(false), 2L)
      assertEquals(GalleryImage.forMedia(media.id.get).map(_.id.get).toSet, ids.toSet)
      assertEquals(GalleryImage.forMedia(media.thumbnail.get.id.get).size, 4, "by its thumbnail too")
      assert(GalleryImage.referencesMedia(media))
      assert(GalleryMediaReferences().references(media))
      assertEquals(GalleryImage.publishedPages().map(_._1), Vector(ids(0), ids(2)).sorted)
      assertEquals(GalleryImage.list("summer", drafts = true).map(_.id.get), ids.reverse, "by position")
      assertEquals(GalleryImage.list(" summer ", drafts = false).map(_.id.get), Vector(ids(2), ids(0)))
      assertEquals(GallerySearch(published = Some(true)).query.count, 2L)
      assertEquals(GallerySearch(collection = Some("winter")).query.count, 0L)
    db.sessionIn(scope("site-b"))(assertEquals(GalleryImage.list("summer", drafts = true).size, 3))

  test("a picture with its fields of three kinds, in two locales"):
    val (_, ids) = pictures("site-c", "autumn", 1)
    val id = ids.head
    db.sessionIn(scope("site-c", "en")):
      val s = Session.current
      val g = s.get[GalleryImage](id)
      assertEquals(g.title.get, "Bild 0", "no English title: the German one")
      assertEquals(g.fields.iterator.map(_.getClass.getSimpleName).toList, List("GalleryTextField", "GalleryBooleanField", "GalleryNumberField"))
      g.title.set("Picture 0")
      g.fields(0).label.set("Artist")
      g.fields(2).asInstanceOf[GalleryNumberField].value.set(Some(BigDecimal("41")))
      g.fields.removeAt(1)
      s.save(g)
    db.sessionIn(scope("site-c", "de")):
      val g = Session.current.get[GalleryImage](id)
      assertEquals((g.title.get, g.fields(0).label.get), ("Bild 0", "Künstler"))
      assertEquals(g.fields.iterator.map(_.key.get).toList, List("artist", "width"))
      assertEquals(g.fields(1).asInstanceOf[GalleryNumberField].value.get, Some(BigDecimal("41")))
    db.sessionIn(scope("site-c", "en")):
      val g = Session.current.get[GalleryImage](id)
      assertEquals((g.title.get, g.fields(0).label.get), ("Picture 0", "Artist"))
    db.sessionIn(scope("site-d"))(assertEquals(Session.current.find[GalleryImage](id), None, "another tenant"))
    assertEquals(sql("""select field_type from "Gallery#Field" where gallery_image_id = $1::uuid order by position""", id.toString),
      Vector("text", "number"))

  test("the schema keeps the application's names and stable ids"):
    val image = db.schema(Reflection.of[Media], Reflection.of[GalleryImage]).table("Gallery#Image").get
    assertEquals(image.id, Some("a21b7c09"))
    assertEquals(image.column("image_id").flatMap(_.id), Some("edcf0927"))
    assertEquals(image.column("title").map(_.sqlType), Some("jsonb"))
    val field = db.schema(Reflection.of[Media], Reflection.of[GalleryImage]).table("Gallery#Field").get
    assertEquals(field.columns.map(_.name).take(5), Vector("id", "tenant", "field_type", "gallery_image_id", "position"))
    assertEquals(field.column("number_value").map(c => (c.sqlType, c.nullable)), Some(("numeric", true)))
    assertEquals(sql("""select obj_description('"Gallery#Field"'::regclass)"""), Vector("scala-ee-orm id=c9582fa1"))
    val diff = com.anjunar.scalaee.orm.schema.SchemaDiff(db.schema(Reflection.of[Media], Reflection.of[GalleryImage]), com.anjunar.scalaee.orm.schema.Catalog.read(source))
    assertEquals(diff, Vector.empty, "the database as derived")
