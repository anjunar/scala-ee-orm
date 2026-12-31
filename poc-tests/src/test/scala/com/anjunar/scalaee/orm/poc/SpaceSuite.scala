package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.ConstraintKind
import com.anjunar.scalaee.orm.ddl.{DdlBackend, DdlManager, MigrationOptions, MigrationRefused, MigrationStatus, SpaceMigration}
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.policy.PolicyConditions
import com.anjunar.scalaee.property.path.PropertyPath
import com.anjunar.scalaee.property.policy.testkit.KitCaller
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.{ClassDescriptor, Reflection}

/** Spaces of a tenant (docs/ARCHITECTURE.md 8.1.1, docs/spaces/report.md), the same cases on each database: two spaces
  * never see each other, the database refuses a row that names another space's, keys are a space's, and the read mode
  * across the spaces of one tenant writes nothing and stays in its tenant.
  */
abstract class SpaceCases extends munit.FunSuite:
  protected var db: Database = null
  protected def open(): Database
  protected def backend: DdlBackend
  protected def foreignKey: String // the state of a refused reference

  protected val model: Seq[ClassDescriptor[?]] = Seq(Reflection.of[SpMember], Reflection.of[SpTag], Reflection.of[SpPage],
    Reflection.of[SpCountry], Reflection.of[SpStay], Reflection.of[SpVisit], Reflection.of[SpRemark], Reflection.of[SpEntry], Reflection.of[SpNews], Reflection.of[SpEssay], Reflection.of[SpEdition])

  override def beforeAll(): Unit =
    db = open()
    db.recreateSchema(model*)

  override def afterAll(): Unit = db.source.close()

  protected def sql(text: String): Vector[String | Null] =
    val c = db.source.lease()
    try c.query(text, Nil) finally c.release(false)

  private val own = new UUID(0, 0) // the space of a site's own content
  protected def in(tenant: String, space: UUID): SessionScope = SessionScope(tenant = Some(tenant), space = Some(space))

  /** A tenant of its own for each test, so that none counts another's rows. */
  private var tenants = 0
  protected def fresh(): String = { tenants += 1; s"t$tenants" }

  protected def member(tenant: String, name: String): UUID = db.sessionIn(SessionScope(tenant = Some(tenant))):
    val m = SpMember(); m.name.set(name); Session.current.save(m); m.id.get

  private def tag(name: String)(using s: Session): SpTag = { val t = SpTag(); t.name.set(name); s.save(t); t }

  /** A page with everything an aggregate can have: `<slug>`, two blocks with a note and a tag, a cover, links. */
  protected def page(slug: String, author: Option[UUID] = None)(using s: Session): SpPage =
    val t = tag(s"$slug tag")
    val p = SpPage(); p.slug.set(slug); p.title.set(s"$slug title"); p.body.set(Deferred.of(s"$slug body"))
    author.foreach(a => { p.author.set(Ref(a)); p.readers.add(Ref(a)) })
    val c = SpCover(); c.picture.set(s"$slug.png"); p.cover.set(Some(c))
    for i <- 1 to 2 do
      val b = SpBlock(); b.text.set(s"$slug $i"); b.tags.add(Ref.of(t))
      val n = SpNote(); n.text.set(s"$slug note $i"); b.notes.add(n)
      p.blocks.add(b)
    p.tags.add(Ref.of(t))
    s.save(p)
    p

  private def slugs(using s: Session): Vector[String] = s.query[SpPage].orderBy(_.slug.asc).list.map(_.slug.get)

  /** A statement refused before the database heard of it. */
  protected def unsent[E <: Throwable: scala.reflect.ClassTag](part: String)(work: => Any)(using s: Session): Unit =
    val before = s.statementCount
    val e = intercept[E](work: Unit)
    assert(e.getMessage.contains(part), e.getMessage)
    assertEquals(s.statementCount, before, "nothing was sent")

  // ---- the schema ----------------------------------------------------------------------------------------------------

  test("the schema: a required uuid column in every table of the aggregate, keys with the tenant and the space"):
    val s = db.schema(model*)
    for t <- Seq("sp_tag", "sp_page", "sp_cover", "sp_block", "sp_note", "sp_page_tags", "sp_page_related", "sp_page_readers",
        "sp_block_tags", "sp_visit", "sp_entry", "sp_news") do
      val c = s.table(t).getOrElse(fail(s"no table $t in ${s.tables.map(_.name)}")).column("space")
      assertEquals(c.map(x => (x.sqlType, x.nullable, x.default)), Some(("uuid", false, None)), t)
    assertEquals(s.table("sp_member").get.column("space"), None, "a tenant's root has none")
    assert(constraint("sp_page", "parent_id").clause.contains("""references "sp_page" ("tenant", "space", "id")"""))

  private def constraint(table: String, last: String) =
    db.schema(model*).table(table).get.constraints.find(k => k.kind == ConstraintKind.ForeignKey && k.columns.last == last).get

  test("the schema: which keys carry the space"):
    val spaced = Vector("tenant", "space")
    assertEquals(constraint("sp_page", "parent_id").columns, spaced :+ "parent_id")
    assertEquals(constraint("sp_block", "sp_page_id").columns, spaced :+ "sp_page_id")
    assertEquals(constraint("sp_note", "sp_block_id").columns, spaced :+ "sp_block_id")
    assertEquals(constraint("sp_page", "author_id").columns, Vector("tenant", "author_id"), "to a root without a space, as before")
    assertEquals(constraint("sp_member", "favorite_id").columns, Vector("tenant", "favorite_id"), "and from one")
    val uniques = db.schema(model*).table("sp_page").get.constraints.filter(_.kind == ConstraintKind.Unique).map(_.columns).toSet
    assertEquals(uniques, Set(Vector("tenant", "id"), Vector("tenant", "space", "id"), Vector("tenant", "space", "slug"), Vector("tenant", "alias")))
    val alone = intercept[MappingException](db.mappingOf(Reflection.of[BadSpaceAlone]))
    assert(alone.getMessage.contains("needs @TenantScoped"), alone.getMessage)
    val link = intercept[MappingException](db.schema(Reflection.of[BadSpaceLink]))
    assert(link.getMessage.contains("bad_space_link"), link.getMessage)

  test("a scope: a space needs its tenant; one space or every one; 2.0's ways to make one"):
    intercept[IllegalArgumentException](SessionScope(space = Some(own)))
    intercept[IllegalArgumentException](SessionScope(everySpace = true))
    intercept[IllegalArgumentException](SessionScope(tenant = Some("a"), space = Some(own), everySpace = true))
    assertEquals(SessionScope(Some("a"), Some("de")), new SessionScope(Some("a"), Some("de"), None, false))
    assertEquals(in("a", own).copy(locale = Some("de")).space, Some(own))
    val every = SessionScope.everySpace("a")
    assertEquals((every.tenant, every.space, every.everySpace), (Some("a"), None, true))

  // ---- one space ------------------------------------------------------------------------------------------------------

  test("two spaces of a tenant never see each other: loads, collections, links, queries, bulk statements"):
    val t      = fresh()
    val (g, h) = (UUID.randomUUID(), UUID.randomUUID())
    val a      = db.sessionIn(in(t, g))(page("a").id.get)
    val b      = db.sessionIn(in(t, h))(page("b").id.get)
    for table <- Seq("sp_page", "sp_cover", "sp_block", "sp_note", "sp_page_tags", "sp_block_tags", "sp_tag") do
      assertEquals(sql(s"select count(*) from $table where tenant = '$t' and space = '$g'").head.toString,
        sql(s"select count(*) from $table where tenant = '$t' and space = '$h'").head.toString, table)
      assertNotEquals(sql(s"select count(*) from $table where tenant = '$t' and space = '$g'").head.toString, "0", table)
    db.sessionIn(in(t, g)):
      val s = Session.current
      assertEquals(s.find[SpPage](b), None, "another space's root is not there")
      assertEquals(s.findAll(Reflection.of[SpPage], Seq(a, b)).keySet, Set(a))
      val p = s.get[SpPage](a)
      assertEquals(s.spaceOf(p), Some(g))
      assertEquals(p.blocks.iterator.map(x => (x.text.get, x.notes.iterator.map(_.text.get).toList, x.tags.size)).toList,
        List(("a 1", List("a note 1"), 1), ("a 2", List("a note 2"), 1)))
      assertEquals(p.tags.iterator.map(_.get.name.get).toList, List("a tag"))
      assertEquals((p.cover.get.get.picture.get, p.body.get.get, p.title.get), ("a.png", "a body", "a title"))
      assertEquals(slugs, Vector("a"))
      assertEquals(s.query[SpPage].where(x => exists(x.blocks.each.text like "b%")).count, 0L)
      assertEquals(s.query[SpPage].where(x => x.cover.get.get.picture === "b.png").count, 0L)
      assertEquals(s.query[SpTag].where(x => existsIn[SpPage](p => p.slug === "b" && x.name === "b tag")).count, 0L)
      assertEquals(s.query[SpPage].joinWhere[SpTag]((_, x) => x.name === "b tag").count, 0L)
      assertEquals(s.query[SpPage].select(_ => count).list, Vector(1L))
      assertEquals(s.query[SpPage].select(x => tuple(x.space, x.slug.col)).list, Vector((g, "a")))
      assertEquals(s.query[SpPage].where(_.space === h).count, 0L)
      assertEquals(s.elements[SpPage, SpBlock](_.blocks).list.size, 2)
      assertEquals(s.update[SpPage].set(_.title := "x").where(_.slug === "b").execute(), 0)
      assertEquals(s.deleteWhere[SpPage](_.slug === "b"), 0)
    db.sessionIn(in(t, h)):
      val s = Session.current
      val p = s.get[SpPage](b)
      p.blocks.removeAt(0); p.views.set(3); p.tags.clear(); p.cover.set(None)
      s.save(p)
      s.forceIncrement(p)
    db.sessionIn(in(t, h)):
      val p = Session.current.get[SpPage](b)
      assertEquals((p.blocks.size, p.views.get, p.tags.size, p.cover.get, p.version.get), (1, 3, 0, None, 2L))
      assertEquals(p.title.get, "b title", "the other space's bulk update did not reach it")
      Session.current.delete(p)
    assertEquals(db.sessionIn(in(t, g))(slugs), Vector("a"))
    assertEquals(db.sessionIn(in(t, h))(slugs), Vector.empty)
    assertEquals(sql(s"select count(*) from sp_block where tenant = '$t'").head.toString, "2")

  test("a root of one space saved or deleted in another is stale; nothing is written"):
    val t      = fresh()
    val (g, h) = (UUID.randomUUID(), UUID.randomUUID())
    val p      = db.sessionIn(in(t, g))(page("a"))
    p.views.set(9)
    db.sessionIn(in(t, h)):
      intercept[StaleAggregate](Session.current.save(p))
    db.sessionIn(in(t, h)):
      intercept[StaleAggregate](Session.current.delete(p))
    assertEquals(db.sessionIn(in(t, g))(Session.current.get[SpPage](p.id.get).views.get), 0)

  test("the same space in two tenants is two: a site's own content"):
    val (a, b) = (fresh(), fresh())
    val x = db.sessionIn(in(a, own))(page("same").id.get)
    val y = db.sessionIn(in(b, own))(page("same").id.get)
    for (t, mine, other) <- Seq((a, x, y), (b, y, x)); scope <- Seq(in(t, own), SessionScope.everySpace(t)) do db.sessionIn(scope):
      val s = Session.current
      assertEquals((s.find[SpPage](mine).isDefined, s.find[SpPage](other).isDefined), (true, false))
      assertEquals(s.query[SpPage].list.map(_.id.get), Vector(mine))

  test("without a space every statement of such an aggregate is refused before it is sent; the tenant's are not"):
    val t = fresh()
    val m = member(t, "ada")
    val p = db.sessionIn(in(t, own))(page("a"))
    db.sessionIn(SessionScope(tenant = Some(t))):
      given s: Session = Session.current
      assertEquals(s.get[SpMember](m).name.get, "ada")
      def no(work: => Any) = unsent[IllegalStateException]("space")(work)
      no(s.find[SpPage](p.id.get))
      no(s.query[SpPage].list)
      no(s.query[SpPage].count)
      no(s.query[SpMember].where(x => x.favorite.get.get.slug === "a").list)
      no(s.query[SpMember].where(x => existsIn[SpPage](y => y.slug.col === x.name.col)).list)
      no(s.save(SpPage()))
      no(s.deleteWhere[SpPage](_.slug === "a"))
      no(s.update[SpPage].set(_.views := 1).execute())
      no(s.rows(sql"select slug from sp_page".from[SpPage]))
      no(s.rows(sql"select slug from sp_page"))
      no(s.execute(sql"update sp_page set views = 1"))
    // nor without a tenant, whatever raw SQL may read there of the others
    db.session:
      given s: Session = Session.current
      unsent[IllegalStateException]("space")(s.rows(sql"select slug from sp_page"))
      unsent[IllegalStateException]("space")(s.rows(sql"select slug from sp_page".from[SpPage]))
      unsent[IllegalStateException]("space")(s.execute(sql"delete from sp_block"))
      assertEquals(s.rows(sql"select name from sp_member where tenant = $t").size, 1)

  test("the database refuses a row that names one of another space, and takes one that names the tenant's"):
    val t      = fresh()
    val (g, h) = (UUID.randomUUID(), UUID.randomUUID())
    val ada    = member(t, "ada")
    val a      = db.sessionIn(in(t, g))(page("a", Some(ada)))
    def refused(work: Session ?=> SpPage): Unit =
      val e = intercept[DatabaseError](db.sessionIn(in(t, h))(Session.current.save(work)))
      assertEquals(e.sqlState, foreignKey)
    refused { val p = SpPage(); p.slug.set("p"); p.parent.set(Ref(a.id.get)); p }
    refused { val p = SpPage(); p.slug.set("p"); p.related.add(Ref(a.id.get)); p }
    refused { val p = SpPage(); p.slug.set("p"); p.tags.add(Ref(a.tags.iterator.next().id.get)); p }
    refused:
      val p = SpPage(); p.slug.set("p"); val b = SpBlock(); b.tags.add(Ref(a.tags.iterator.next().id.get)); p.blocks.add(b); p
    // neither does a statement of somebody else's bring a row over
    intercept[Exception](sql(s"update sp_block set space = '$h' where sp_page_id = '${a.id.get}'"))
    db.sessionIn(in(t, h)):
      val s = Session.current
      val p = page("p", Some(ada))
      val q = SpPage(); q.slug.set("q"); q.parent.set(Ref.of(p)); q.related.add(Ref.of(p)); s.save(q)
      assertEquals(s.query[SpPage].where(_.parent.get.get.slug === "p").list.map(_.slug.get), Vector("q"))
    db.sessionIn(in(t, h)):
      val q = Session.current.query[SpPage].where(_.slug === "q").list.head
      assertEquals(q.parent.get.get.slug.get, "p")
      assertEquals(q.parent.get.get.author.get.get.name.get, "ada")
      assertEquals(q.related.iterator.map(_.get.slug.get).toList, List("p"))

  test("a unique value is a space's, and one across the spaces its tenant's"):
    val (t, u) = (fresh(), fresh())
    val (g, h) = (UUID.randomUUID(), UUID.randomUUID())
    def save(tenant: String, space: UUID, slug: String, alias: Option[String]): Unit = db.sessionIn(in(tenant, space)):
      val p = SpPage(); p.slug.set(slug); p.alias.set(alias); Session.current.save(p)
    save(t, g, "start", Some("ada"))
    save(t, h, "start", None)
    save(u, g, "start", Some("ada"))
    assertEquals(intercept[UniqueViolation](save(t, g, "start", None)).constraint, "sp_page_tenant_space_slug_key")
    assertEquals(intercept[UniqueViolation](save(t, h, "other", Some("ada"))).constraint, "sp_page_tenant_alias_key")

  test("a hierarchy, a case-class root, a value's space"):
    val t      = fresh()
    val (g, h) = (UUID.randomUUID(), UUID.randomUUID())
    val id     = UUID.randomUUID()
    db.sessionIn(in(t, g)):
      val s = Session.current
      val x = SpText(); x.label.set("x"); x.text.set("words"); s.save(x)
      val y = SpPicture(); y.label.set("y"); y.file.set("y.png"); s.save(y)
      s.saveValue(SpNews(id, -1, "news"))
    db.sessionIn(in(t, h)):
      val s = Session.current
      val x = SpText(); x.label.set("z"); s.save(x)
      s.saveValue(SpNews(UUID.randomUUID(), -1, "news"))
      assertEquals(s.query[SpEntry].list.map(_.label.get), Vector("z"))
      assertEquals(s.query[SpPicture].list, Vector.empty)
      assertEquals(news(s).map(_.id == id), Vector(false))
    db.sessionIn(SessionScope.everySpace(t)):
      val s = Session.current
      assertEquals(s.query[SpEntry].orderBy(_.label.asc).list.map(e => (e.label.get, s.spaceOf(e))), Vector(("x", Some(g)), ("y", Some(g)), ("z", Some(h))))
      assertEquals(s.query[SpText].count, 2L)
      assertEquals(news(s).map(n => s.spaceOfValue(n).get).toSet, Set(g, h))
      intercept[IllegalStateException](s.saveValue(SpNews(UUID.randomUUID(), -1, "no")))

  private def news(s: Session): Vector[SpNews] =
    s.valueSelection(Vector(summon[com.anjunar.scalaee.reflection.TypeToken[SpNews]]), Vector.empty, Vector.empty, None, None).root[SpNews](0)

  // ---- raw SQL --------------------------------------------------------------------------------------------------------

  private def texts(rows: Vector[Json.Obj]): Vector[String] = rows.map(_.fields.head._2 match { case Json.Str(x) => x; case o => o.render }).sorted

  test("raw SQL reads the session's space where it declares its sources, and is refused where it does not"):
    val t      = fresh()
    val (g, h) = (UUID.randomUUID(), UUID.randomUUID())
    db.sessionIn(in(t, g)) { page("a"); page("b") }
    db.sessionIn(in(t, h))(page("c"))
    db.sessionIn(in(fresh(), g))(page("d"))
    def everything = sql"select p.slug || ' ' || b.text as x from sp_page p join sp_block b on b.sp_page_id = p.id where b.position = 0".from[SpPage]
    db.sessionIn(in(t, g)):
      given s: Session = Session.current
      assertEquals(texts(s.rows(everything)), Vector("a a 1", "b b 1"))
      for name <- Seq("sp_page", "\"sp_page\"", "SP_PAGE", "sp_block", "sp_page_tags") do
        unsent[IllegalArgumentException]("space-scoped")(s.rows(Fragment(Vector(s"select 1 from $name"), Vector.empty)))
        unsent[IllegalArgumentException]("space-scoped")(s.execute(Fragment(Vector(s"delete from $name"), Vector.empty)))
      val schema = if s.db.dialect.name == "sqlite" then "main" else "public"
      unsent[IllegalArgumentException]("with its schema")(s.rows(Fragment(Vector(s"select slug from $schema.sp_page"), Vector.empty).from[SpPage]))
      unsent[IllegalArgumentException]("with its schema")(s.rows(Fragment(Vector(s"select p.slug from sp_page p, \"$schema\" . \"sp_page\" q"), Vector.empty).from[SpPage]))
      // inside a query a fragment cannot declare what it reads
      val sub = intercept[IllegalArgumentException](s.query[SpTag].where(_ => raw(sql"(select count(*) from sp_page) > 0")).list)
      assert(sub.getMessage.contains("sp_page"), sub.getMessage)
      assertEquals(s.query[SpPage].where(_ => raw(sql"slug = ${"a"}")).count, 1L, "a condition of the row's own columns is one")
    db.sessionIn(in(t, h))(assertEquals(texts(Session.current.rows(everything)), Vector("c c 1")))
    db.sessionIn(SessionScope.everySpace(t)):
      given s: Session = Session.current
      assertEquals(texts(s.rows(everything)), Vector("a a 1", "b b 1", "c c 1"))
      assertEquals(texts(s.rows(sql"select space || '' as x from sp_page group by space".from[SpPage])).toSet, Set(g.toString, h.toString))
      unsent[IllegalArgumentException]("space-scoped")(s.rows(sql"select slug from sp_page"))
      unsent[IllegalStateException]("session")(s.execute(sql"update sp_member set name = 'x'"))

  // ---- every space ----------------------------------------------------------------------------------------------------

  test("a session of every space: loads, collections, links, references and queries across one tenant's spaces"):
    val (t, other) = (fresh(), fresh())
    val gs = Vector("ada", "bob").map(n => n -> member(t, n))
    val ids = for (n, g) <- gs yield db.sessionIn(in(t, g)):
      val p = page(s"$n 1", Some(g))
      val q = SpPage(); q.slug.set(s"$n 2"); q.parent.set(Ref.of(p)); q.related.add(Ref.of(p)); Session.current.save(q)
      p.id.get
    db.sessionIn(in(other, gs.head._2))(page("hidden"))
    db.sessionIn(SessionScope.everySpace(t)):
      val s = Session.current
      assertEquals(slugs, Vector("ada 1", "ada 2", "bob 1", "bob 2"))
      val (a, b) = (s.get[SpPage](ids(0)), s.get[SpPage](ids(1)))
      assertEquals((s.spaceOf(a), s.spaceOf(b)), (Some(gs(0)._2), Some(gs(1)._2)))
      assertEquals(b.blocks.iterator.map(x => (x.text.get, x.notes.iterator.map(_.text.get).toList, x.tags.iterator.map(_.get.name.get).toList)).toList,
        List(("bob 1 1", List("bob 1 note 1"), List("bob 1 tag")), ("bob 1 2", List("bob 1 note 2"), List("bob 1 tag"))))
      assertEquals((b.cover.get.get.picture.get, b.body.get.get, b.title.get, b.readers.iterator.map(_.get.name.get).toList),
        ("bob 1.png", "bob 1 body", "bob 1 title", List("bob")))
      assertEquals(s.spaceOf(b.tags.iterator.next().get), Some(gs(1)._2), "a root that a reference loaded too")
      // the space is a column: select, compare, group, join
      assertEquals(s.query[SpPage].select(p => tuple(p.space, count)).groupBy(_.space).list.toSet, gs.map((_, g) => (g, 2L)).toSet)
      assertEquals(s.query[SpPage].where(_.space === gs(0)._2).orderBy(_.slug.asc).list.map(_.slug.get), Vector("ada 1", "ada 2"))
      assertEquals(s.query[SpPage].where(_.space isIn Seq(gs(1)._2)).count, 2L)
      assertEquals(s.query[SpPage].joinWhere[SpMember]((p, m) => p.space === m.id.col && m.name === "bob")
        .list.map((p, m) => (p.slug.get, m.name.get)).toSet, Set(("bob 1", "bob"), ("bob 2", "bob")))
      assertEquals(s.query[SpMember].where(m => existsIn[SpPage](p => p.space === m.id.col && p.slug === "ada 2")).list.map(_.name.get), Vector("ada"))
      assertEquals(s.query[SpPage].where(p => p.parent.get.get.space === gs(0)._2).list.map(_.slug.get), Vector("ada 2"))
      assertEquals(s.query[SpPage].where(p => exists(p.blocks.each.text like "bob%")).count, 1L)
      val first = s.query[SpPage].orderBy(_.slug.asc).page(3, None)
      assertEquals(first.items.map(_.slug.get), Vector("ada 1", "ada 2", "bob 1"))
      val m = s.get[SpMember](gs.head._2)
      assertEquals(s.spaceOf(m), None, "a root without a space")
      intercept[IllegalArgumentException](s.spaceOf(SpPage()))

  test("a session of every space writes nothing: not a root of a space, nor of the tenant, nor in a transaction"):
    val t = fresh()
    val g = UUID.randomUUID()
    val m = member(t, "ada")
    val p = db.sessionIn(in(t, g))(page("a").id.get)
    db.sessionIn(SessionScope.everySpace(t)):
      given s: Session = Session.current
      val (page, ada) = (s.get[SpPage](p), s.get[SpMember](m))
      page.views.set(5); ada.name.set("eve")
      def no(work: => Any) = unsent[IllegalStateException]("")(work)
      no(s.save(page)); no(s.saveAll(Seq(page))); no(s.delete(page)); no(s.forceIncrement(page)); no(s.insert(SpPage()))
      no(s.save(ada)); no(s.delete(ada))
      no(s.update[SpPage].set(_.views := 1).execute()); no(s.deleteWhere[SpPage](_.slug === "a")); no(s.deleteMatching[SpPage](raw(sql"true")))
      no(s.update[SpMember].set(_.name := "x").execute()); no(s.execute(sql"delete from sp_member"))
      s.transaction:
        assertEquals(s.query[SpPage].count, 1L)
        intercept[IllegalStateException](s.save(page))
      s.transactionWith(TransactionOptions(propagation = Propagation.RequiresNew)):
        intercept[IllegalStateException](Session.current.deleteWhere[SpPage](_.slug === "a"))
    // the unit of work of a request, whatever it was asked for
    val unit = new UnitOfWork(db, SessionScope.everySpace(t), WorkMode.Write(TransactionOptions()))
    intercept[IllegalStateException](unit.session.deleteWhere[SpPage](_.slug === "a"))
    assertEquals(unit.session.query[SpPage].count, 1L)
    unit.beforeBody(failed = false)
    unit.end()
    intercept[IllegalArgumentException](db.liveIn(SessionScope.everySpace(t))(()))
    db.sessionIn(in(t, g))(assertEquals(Session.current.get[SpPage](p).views.get, 0))

  // ---- a whole space ----------------------------------------------------------------------------------------------------

  test("the roots with a space, in the order in which they can be deleted: a space goes, another stays"):
    val t      = fresh()
    val (g, h) = (UUID.randomUUID(), UUID.randomUUID())
    val roots  = db.spaceRoots
    val names  = roots.map(_.name)
    assertEquals(names.distinct, names)
    assertEquals(Set("SpTag", "SpPage", "SpVisit", "SpEntry", "SpNews").diff(names.toSet), Set.empty[String])
    assert(!names.contains("SpMember") && !names.contains("SpText") && !names.contains("SpBlock"), names.toString)
    assert(names.indexOf("SpPage") < names.indexOf("SpTag"), s"a page refers to its tags: $names")
    for s <- Seq(g, h) do db.sessionIn(in(t, s)) { page("a"); page("b"); Session.current.saveValue(SpNews(UUID.randomUUID(), -1, "n")) }
    val mine = roots.filter(r => model.exists(_.id.value == r.id.value))
    db.sessionIn(in(t, g)):
      val s = Session.current
      assertEquals(mine.filterNot(_.name == "SpNews").map(r => r.name -> s.queryOf(r).count).toMap, Map("SpTag" -> 2L, "SpPage" -> 2L, "SpVisit" -> 0L, "SpRemark" -> 0L, "SpEntry" -> 0L,
        "SpEssay" -> 0L, "SpEdition" -> 0L))
      s.transaction(mine.foreach(r => s.deleteMatching(r, raw(sql"true"))))
    for table <- Seq("sp_page", "sp_block", "sp_note", "sp_tag", "sp_page_tags", "sp_news") do
      assertEquals(sql(s"select count(*) from $table where tenant = '$t' and space = '$g'").head.toString, "0", table)
      assertNotEquals(sql(s"select count(*) from $table where tenant = '$t' and space = '$h'").head.toString, "0", table)

  /** Two essays that refer to each other, each with its current edition and a note on the other's. */
  private def essays()(using s: Session): Unit =
    val (a, b) = (SpEssay(), SpEssay())
    s.save(a); s.save(b)
    val (x, y) = (SpEdition(), SpEdition())
    x.essay.set(Ref.of(a)); y.essay.set(Ref.of(b)); s.save(x); s.save(y)
    for (essay, own, other, others) <- Seq((a, x, b, y), (b, y, a, x)) do
      essay.current.set(Ref.of(own)); essay.related.add(Ref.of(other))
      val n = SpEssayNote(); n.about.set(Ref.of(others)); essay.notes.add(n)
      s.save(essay)

  test("a whole space goes in one step, from another space's session and with the root it is named by"):
    val (t, u) = (fresh(), fresh())
    val g      = member(t, "ada") // the space is hers
    val h      = UUID.randomUUID()
    val tables = Seq("sp_page", "sp_cover", "sp_block", "sp_note", "sp_tag", "sp_page_tags", "sp_page_related", "sp_news", "sp_essay",
      "sp_essay_note", "sp_essay_related", "sp_edition_of_essay")
    def rows(tenant: String, space: UUID) = tables.map(n => n -> sql(s"select count(*) from $n where tenant = '$tenant' and space = '$space'").head.toString.toInt)
    for (tenant, space) <- Seq(t -> g, t -> h, u -> g) do
      db.sessionIn(in(tenant, space)):
        val s = Session.current
        val (a, b) = (page("a"), page("b"))
        a.parent.set(Ref.of(b)); a.related.add(Ref.of(b)); s.save(a)
        b.related.add(Ref.of(a)); s.save(b)
        s.saveValue(SpNews(UUID.randomUUID(), -1, "n")): Unit
        essays()
    val others = Seq(rows(t, h), rows(u, g))
    assert(others.flatten.forall(_._2 > 0), others.toString)
    // a row without a space still names one of its pages: nothing goes
    val eve = member(t, "eve")
    db.sessionIn(in(t, g)) { val s = Session.current; val m = s.get[SpMember](eve); m.favorite.set(Ref(s.query[SpPage].orderBy(_.slug.asc).list.head.id.get)); s.save(m) }
    val before = rows(t, g)
    intercept[StillReferenced](db.sessionIn(in(t, own))(Session.current.deleteSpace(g, model)))
    assertEquals(rows(t, g), before)
    db.sessionIn(in(t, own)) { val s = Session.current; val m = s.get[SpMember](eve); m.favorite.set(Ref.empty); s.save(m) }
    // with the member, in one transaction
    db.sessionIn(in(t, own)):
      val s = Session.current
      s.transaction:
        assertEquals(s.deleteSpace(g, model), 2 + 2 + 1 + 2 + 2, "pages, tags, news, essays and editions")
        s.delete(s.get[SpMember](g))
    assertEquals(rows(t, g).map(_._2).sum, 0)
    assertEquals(Seq(rows(t, h), rows(u, g)), others, "another space, and another tenant's of the same id")
    db.sessionIn(in(t, h))(assertEquals(Session.current.deleteSpace(h, model), 9, "and its own"))
    assertEquals(rows(t, h).map(_._2).sum, 0)

  test("only a writing session of a tenant deletes a space"):
    val g = UUID.randomUUID()
    val t = fresh()
    for s <- Seq(SessionScope.everySpace(t), SessionScope()) do
      db.sessionIn(s) { given now: Session = Session.current; unsent[IllegalStateException]("")(now.deleteSpace(g, model)) }
    given s: Session = db.openSession(readOnly = true, in(t, g))
    unsent[IllegalStateException]("read-only")(s.deleteSpace(g, model))
    s.close()

  test("roots that refer to each other: the one that no required reference names goes first"):
    val names = db.spaceRoots.map(_.name)
    assert(names.indexOf("SpEdition") < names.indexOf("SpEssay"), names.toString)

  test("whether a root is referenced is asked in the session's space, or across them"):
    val t      = fresh()
    val (g, h) = (UUID.randomUUID(), UUID.randomUUID())
    val ada    = member(t, "ada")
    val p      = db.sessionIn(in(t, g))(page("a", Some(ada)))
    val key    = db.referencesTo(Reflection.of[SpMember], model*).find(k => k.table == "sp_page" && k.column == "author_id").get
    assert(db.sessionIn(in(t, g))(Session.current.isReferenced(key, ada)))
    assert(!db.sessionIn(in(t, h))(Session.current.isReferenced(key, ada)))
    assert(db.sessionIn(SessionScope.everySpace(t))(Session.current.isReferenced(key, ada)))
    assert(!db.sessionIn(SessionScope.everySpace(fresh()))(Session.current.isReferenced(key, ada)))
    db.sessionIn(SessionScope(tenant = Some(t))) { given s: Session = Session.current; unsent[IllegalStateException]("space")(s.isReferenced(key, ada)) }
    assertEquals(p.readers.size, 1)

  // ---- live queries (8.5) -----------------------------------------------------------------------------------------------

  private def until(what: String)(done: => Boolean): Unit =
    val end = System.nanoTime() + 10_000_000_000L
    while !done && System.nanoTime() < end do Thread.sleep(2)
    assert(done, what)

  private def settled(q: LiveQuery): Long =
    until("the first run")(q.runs > 0)
    var before = -1L
    while before != q.runs do { before = q.runs; Thread.sleep(150) }
    before

  test("a live query of a space does not run for another space's changes, and does for its own, the tenant's and a cascade's"):
    val t      = fresh()
    val (g, h) = (UUID.randomUUID(), UUID.randomUUID())
    val ada    = member(t, "ada")
    @volatile var seen = Vector.empty[String]
    @volatile var visits = 0L
    val q = db.liveIn(in(t, g)) { seen = slugs; Session.current.query[SpMember].count: Unit }
    val v = db.liveIn(in(t, g)) { visits = Session.current.query[SpVisit].count }
    settled(v)
    var runs = settled(q)
    db.sessionIn(in(t, h)) { val p = page("other"); p.views.set(1); Session.current.save(p) }
    db.sessionIn(in(fresh(), g))(page("other"))
    assertEquals(settled(q), runs, "another space's changes")
    db.sessionIn(in(t, g))(page("mine"))
    until("its own")(seen == Vector("mine"))
    // a change of another space's session to a table without a space is this one's business
    runs = settled(q)
    db.sessionIn(in(t, h)) { val m = Session.current.get[SpMember](ada); m.name.set("x"); Session.current.save(m) }
    until("the tenant's")(q.runs > runs)
    // what a member's deletion takes with it was in anybody's space
    db.sessionIn(in(t, g)) { val v = SpVisit(); v.member.set(Some(ada)); Session.current.save(v) }
    until("a visit")(visits == 1)
    settled(v)
    db.sessionIn(in(t, h)) { val s = Session.current; s.delete(s.get[SpMember](ada)) }
    until("the cascade")(visits == 0)
    // the space itself goes, from another space's session
    db.sessionIn(in(t, h))(Session.current.deleteSpace(g, model): Unit)
    until("the space")(seen.isEmpty)
    q.close(); v.close()

  test("a live query of a tenant runs for what another tenant's session deletes with a root of nobody"):
    val (t, u) = (fresh(), fresh())
    val c = db.session { val x = SpCountry(); Session.current.save(x); x.id.get }
    db.sessionIn(SessionScope(tenant = Some(t))) { val x = SpStay(); x.country.set(Some(c)); Session.current.save(x) }
    @volatile var stays = 0L
    val q = db.liveIn(SessionScope(tenant = Some(t))) { stays = Session.current.query[SpStay].count }
    settled(q)
    assertEquals(stays, 1L)
    db.sessionIn(SessionScope(tenant = Some(u))) { val s = Session.current; s.delete(s.get[SpCountry](c)) }
    until("the cascade")(stays == 0)
    q.close()

  test("a change names its space, and says it to other servers"):
    val t = fresh()
    val g = UUID.randomUUID()
    val heard = new java.util.concurrent.ConcurrentLinkedQueue[DataChange]
    val listens = db.onChange(c => { val _ = heard.add(c) })
    val id = db.sessionIn(in(t, g)) { val x = SpTag(); Session.current.save(x); x.id.get }
    listens.close()
    val change = heard.poll()
    assertEquals(change, DataChange(Map("sp_tag" -> Some(Set(id))), Some(t), Some(g)))
    assertEquals(DataChange.parse(change.render), change)
    assertEquals(DataChange.parse(s"""{"tenant":"$t","rows":{"sp_tag":null}}""").space, None, "2.0's message")
    assertEquals(change.and(DataChange(Map.empty, Some(t), Some(UUID.randomUUID()))).space, None)

  // ---- existing tables (14.6) --------------------------------------------------------------------------------------------

  test("the DDL manager gives tables with rows a space: backfilled, keys replaced, nothing lost"):
    val t = fresh()
    for name <- Seq("sp_old_link", "sp_old_part", "sp_old_site", DdlManager.History) do sql(db.dialect.dropTable(name))
    val m = new DdlManager(db, backend)
    assertEquals(m.migrate(Reflection.of[SpSiteV1]).status, MigrationStatus.Created)
    val ids = db.sessionIn(SessionScope(tenant = Some(t))):
      val s = Session.current
      val a = SpSiteV1(); a.slug.set("a"); val p = SpPartV1(); p.text.set("part"); a.parts.add(p); s.save(a)
      val b = SpSiteV1(); b.slug.set("b"); b.home.set(Ref.of(a)); b.links.add(Ref.of(a)); s.save(b)
      Seq(a, b).map(_.id.get)
    val refused = intercept[MigrationRefused](m.migrate(Reflection.of[SpSiteV2]))
    assert(refused.plan.blockers.exists(_.contains("sp_old_site.space")), refused.plan.toString)
    val options = MigrationOptions(backfills = SpaceMigration.backfills("spaces", db, own))
    val plan    = m.migrate(options, Reflection.of[SpSiteV2])
    assertEquals(plan.status, MigrationStatus.Migrated)
    assertEquals(plan.steps.toSet, Set("backfill spaces:sp_old_site", "backfill spaces:sp_old_part", "backfill spaces:sp_old_link"))
    db.sessionIn(in(t, own)):
      val b = Session.current.get[SpSiteV2](ids(1))
      assertEquals((b.home.get.get.slug.get, b.home.get.get.parts.iterator.map(_.text.get).toList, b.links.iterator.flatMap(_.id).toList),
        ("a", List("part"), List(ids(0))))
    // a second space has a page of the same address now, and none that names the first one's
    val g = UUID.randomUUID()
    db.sessionIn(in(t, g)) { val x = SpSiteV2(); x.slug.set("a"); Session.current.save(x) }
    intercept[UniqueViolation](db.sessionIn(in(t, own)) { val x = SpSiteV2(); x.slug.set("a"); Session.current.save(x) })
    intercept[DatabaseError](db.sessionIn(in(t, g)) { val x = SpSiteV2(); x.slug.set("c"); x.home.set(Ref(ids(0))); Session.current.save(x) })
    assertEquals(m.migrate(options, Reflection.of[SpSiteV2]).status, MigrationStatus.NoChange, "and the database is as the model says (checkLive)")
    for name <- Seq("sp_old_link", "sp_old_part", "sp_old_site", DdlManager.History) do sql(db.dialect.dropTable(name))

  test("a default space: the version before goes on writing, and its rows belong to that space"):
    val t   = fresh()
    val old = SessionScope(tenant = Some(t))
    def before(slug: String, home: Option[UUID] = None) = db.sessionIn(old):
      val x = SpSiteV1(); x.slug.set(slug); val p = SpPartV1(); p.text.set(s"part of $slug"); x.parts.add(p)
      home.foreach { h => x.home.set(Ref(h)); x.links.add(Ref(h)) }
      Session.current.save(x)
      x.id.get
    def parts(id: UUID) = db.sessionIn(in(t, own))(Session.current.get[SpSiteV3](id).parts.iterator.map(_.text.get).toList)
    for name <- Seq("sp_old_link", "sp_old_part", "sp_old_site", DdlManager.History) do sql(db.dialect.dropTable(name))
    val m = new DdlManager(db, backend)
    assertEquals(m.migrate(Reflection.of[SpSiteV1]).status, MigrationStatus.Created)
    val a = before("a")
    assertEquals(m.migrate(Reflection.of[SpSiteV3]).status, MigrationStatus.Migrated, "without a backfill")
    // the version before: it adds, reads, changes and deletes, and its own rules hold
    val b = before("b", Some(a))
    assertEquals(parts(a) ++ parts(b), List("part of a", "part of b"))
    intercept[UniqueViolation](before("a"))
    db.sessionIn(old):
      val x = Session.current.get[SpSiteV1](b)
      assertEquals((x.home.get.get.slug.get, x.links.iterator.flatMap(_.id).toList), ("a", List(a)))
      x.slug.set("c"); x.parts.iterator.next().text.set("changed"); val p = SpPartV1(); p.text.set("new"); x.parts.add(p)
      Session.current.save(x)
    assertEquals(parts(b), List("changed", "new"))
    // another space has its own rows of the same names, and the version before cannot refer to them
    val g    = UUID.randomUUID()
    val hers = db.sessionIn(in(t, g)) { val x = SpSiteV3(); x.slug.set("a"); Session.current.save(x); x.id.get }
    intercept[DatabaseError](before("d", Some(hers)))
    db.sessionIn(old) { val s = Session.current; s.delete(s.get[SpSiteV1](b)) }
    assertEquals(db.sessionIn(SessionScope.everySpace(t))(Session.current.query[SpSiteV3].list.map(_.id.get).toSet), Set(a, hers))
    // back at the version with spaces: nothing to do, and the database is as the model says
    assertEquals(m.migrate(Reflection.of[SpSiteV3]).status, MigrationStatus.NoChange)
    assertEquals(m.drift(), Vector.empty)
    // once the version before is gone, the default may go too
    assertEquals(m.migrate(Reflection.of[SpSiteV2]).status, MigrationStatus.Migrated)
    intercept[DatabaseError](before("e"))
    for name <- Seq("sp_old_link", "sp_old_part", "sp_old_site", DdlManager.History) do sql(db.dialect.dropTable(name))
    assert(intercept[MappingException](new DdlManager(db, backend).preview(Reflection.of[SpWrongDefault])).getMessage.nn.contains("UUID"))

class SpacePostgresSuite extends SpaceCases:
  private val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
  protected def open(): Database =
    val admin = new JdbcSource(server + "postgres?user=postgres")
    val c     = admin.lease()
    c.query("drop database if exists orm_spaces with (force)", Nil)
    c.query("create database orm_spaces", Nil)
    c.release(false)
    admin.close()
    new Database(new JdbcSource(server + "orm_spaces?user=postgres"), locales = Seq("de", "en"))
  protected def backend: DdlBackend = DdlBackend.postgresql
  protected def foreignKey: String  = "23503"

  test("a policy's condition reads the session's space, also in the rows its owner path passes"):
    val t      = fresh()
    val (g, h) = (UUID.randomUUID(), UUID.randomUUID())
    val ada    = member(t, "ada")
    for x <- Seq(g, h) do db.sessionIn(in(t, x)):
      for (slug, who) <- Seq("hers" -> Some(ada), "nobody's" -> None) do
        val r = SpRemark(); r.page.set(Ref.of(page(slug, who))); r.text.set(slug); Session.current.save(r)
    val policy = SpacePolicy.build()
    val c      = policy.session(KitCaller("ada", Some(ada))).condition(PropertyPath[SpRemark](_.text))
    for (scope, n) <- Seq((in(t, g), 1), (SessionScope.everySpace(t), 2), (in(t, UUID.randomUUID()), 0)) do db.sessionIn(scope):
      val q = Session.current.query[SpRemark].withPred(PolicyConditions.pred(c))
      assertEquals(q.list.map(_.text.get), Vector.fill(n)("hers"))
    db.sessionIn(SessionScope(tenant = Some(t))) { given s: Session = Session.current
      unsent[IllegalStateException]("space")(s.query[SpRemark].withPred(PolicyConditions.pred(c)).list) }

class SpaceSqliteSuite extends SpaceCases:
  protected def open(): Database =
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_spaces.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val source: ConnectionSource = SqliteJdbcSource.file(file)
    new Database(source, dialect = Sqlite.dialect, locales = Seq("de", "en"))
  protected def backend: DdlBackend = Sqlite.ddl
  protected def foreignKey: String  = "SQLITE_CONSTRAINT_FOREIGNKEY"
