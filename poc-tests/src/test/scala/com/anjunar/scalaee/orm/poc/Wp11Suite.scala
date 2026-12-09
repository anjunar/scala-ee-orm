package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.ConstraintKind
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP11 (docs/wp11/report.md): many-to-many members, `SetProperty[Ref[T]]` in link tables, on PostgreSQL and SQLite. */
class Wp11Suite extends LabSuite:

  private val roots = Seq(Reflection.of[W11Role], Reflection.of[W11Account], Reflection.of[W11Tag], Reflection.of[W11Doc])

  private def raw(src: ConnectionSource)(text: String): Vector[String | Null] =
    val c = src.lease()
    try c.query(text, Nil) finally c.release(false)

  private def onSqlite(name: String)(body: (Database, ConnectionSource) => Unit): Unit =
    val file = java.nio.file.Paths.get("target", "sqlite", s"orm_wp11_$name.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try body(new Database(lite, dialect = Sqlite.dialect), lite)
    finally lite.close()

  test("the schema: a link table per member, keyed by the pair, the owner's rows cascade, the target's stay; @JoinTable's names"):
    val s = db.schema(roots*)
    def cols(t: String) = s.table(t).get.columns.map(_.name)
    def fks(t: String) = s.table(t).get.constraints.filter(_.kind == ConstraintKind.ForeignKey).map(c => (c.columns, c.references.get, c.cascade))
    assertEquals(cols("wp11_account_roles"), Vector("w11_account_id", "roles_id"))
    assertEquals(s.table("wp11_account_roles").get.constraints.find(_.kind == ConstraintKind.PrimaryKey).get.columns, Vector("w11_account_id", "roles_id"))
    assertEquals(fks("wp11_account_roles"), Vector((Vector("w11_account_id"), "wp11_account", true), (Vector("roles_id"), "wp11_role", false)))
    assertEquals(s.table("wp11_account_roles").get.indexes.map(_.columns), Vector(Vector("roles_id")))
    assertEquals(cols("wp11_membership"), Vector("member", "role"))
    assertEquals(cols("wp11_key_roles"), Vector("w11_key_id", "roles_id"))
    assertEquals(fks("wp11_key_roles").head, (Vector("w11_key_id"), "wp11_key", true))
    // a tenant's: the tenant column, and keys through it (8.1)
    assertEquals(cols("wp11_doc_tags"), Vector("tenant", "w11_doc_id", "tags_id"))
    assertEquals(fks("wp11_doc_tags"), Vector((Vector("tenant", "w11_doc_id"), "wp11_doc", true), (Vector("tenant", "tags_id"), "wp11_tag", false)))
    val bad = intercept[MappingException](db.mappingOf(Reflection.of[BadRefList]))
    assert(bad.getMessage.contains("@OrderColumn is for a ListProperty[Ref[T]]"), bad.getMessage)

  private def lifecycle(on: Database, src: ConnectionSource): Unit =
    val q = raw(src)
    on.recreateSchema(roots*)
    def role(n: String): UUID = on.session { val r = W11Role(); r.name.set(n); Session.current.save(r); r.id.get }
    val (admin, user, guest) = (role("admin"), role("user"), role("guest"))
    def ref(id: UUID) = Ref[W11Role](id)
    def account(n: String, roles: Seq[UUID], members: Seq[UUID] = Nil, keyRoles: Seq[UUID] = Nil): UUID = on.session:
      val a = W11Account()
      a.name.set(n)
      roles.foreach(r => a.roles.add(ref(r)))
      members.foreach(r => a.memberships.add(ref(r)))
      if keyRoles.nonEmpty then
        val k = W11Key(); k.label.set(s"$n-key"); keyRoles.foreach(r => k.roles.add(ref(r))); a.keys.add(k)
      val ch = Session.current.saveChanges(a)
      assert(ch.head.properties.exists(_.property == "roles"), ch.toString)
      a.id.get
    val a1 = account("a1", Seq(admin, user), Seq(guest), Seq(admin))
    val a2 = account("a2", Seq(user))
    val a3 = account("a3", Nil)
    assertEquals(q("select count(*) from wp11_account_roles").head, "3")
    assertEquals(q("select count(*) from wp11_membership").head, "1")
    assertEquals(q("select count(*) from wp11_key_roles").head, "1")

    // loaded on access, in chunks of @BatchSize (4): one statement serves the three accounts
    on.session:
      val s   = Session.current
      val all = s.query[W11Account].orderBy(_.name.asc).list
      assert(!all(0).roles.isLoaded)
      val n0 = s.statementCount
      assertEquals(all(0).roles.snapshot.map(_.id.get).toSet, Set(admin, user))
      assertEquals(s.statementCount - n0, 1)
      assert(all(1).roles.isLoaded && all(2).roles.isLoaded, "the chunk")
      assertEquals(all(2).roles.snapshot, Vector.empty)
      assertEquals(all(0).roles.snapshot.map(_.get.name.get).sorted, Vector("admin", "user"), "references bound to the session")
      assert(!all(0).memberships.isLoaded)
      assertEquals(all(0).memberships.snapshot.map(_.get.name.get), Vector("guest"))
      assertEquals(all(0).keys(0).roles.snapshot.map(_.get.name.get), Vector("admin"))

    // a change: the links' difference under the root's version, in the save's statement(s)
    on.session:
      val s = Session.current
      val a = s.get[W11Account](a1)
      val v = a.version.get
      a.roles.remove(ref(user))
      a.roles.add(ref(guest))
      val ch = s.saveChanges(a)
      assertEquals(ch.size, 1, ch.toString)
      val pc = ch.head.properties.find(_.property == "roles").get
      assertEquals(pc.after, Json.Arr(Vector(admin, guest).sorted.map(i => Json.Str(i.toString))))
      assertEquals(a.version.get, v + 1)
      assert(!s.save(a), "nothing changed, nothing sent")
      // links of an owned entity: the change is the element's
      a.keys(0).roles.add(ref(user))
      val kc = s.saveChanges(a)
      assertEquals(kc.map(c => (c.path, c.properties.map(_.property))), Vector(("W11Account.keys", Vector("roles"))))
      assertEquals(a.version.get, v + 2)
    on.session:
      val a = Session.current.get[W11Account](a1)
      assertEquals(a.roles.snapshot.map(_.id.get).toSet, Set(admin, guest))
      assertEquals(a.keys(0).roles.snapshot.map(_.id.get).toSet, Set(admin, user))

    // queries: includes, hasAny, hasNone, a path through the link to the target, through an owned entity's links
    on.session:
      val s = Session.current
      def names(qr: Query[W11Account]) = qr.orderBy(_.name.asc).list.map(_.name.get)
      val adminRole = s.get[W11Role](admin)
      assertEquals(names(s.query[W11Account].where(_.roles.includes(adminRole))), Vector("a1"))
      assertEquals(names(s.query[W11Account].where(_.roles.includesId(user))), Vector("a2"))
      // F-C4-13: any or all of several ids, one condition, the ids a value of the query
      val wanted = Seq(user, guest, UUID.randomUUID())
      assertEquals(names(s.query[W11Account].where(_.roles.includesAnyId(wanted))), Vector("a1", "a2"))
      assertEquals(names(s.query[W11Account].where(_.roles.includesAnyId(Nil))), Vector.empty, "no ids: false")
      assertEquals(names(s.query[W11Account].where(_.roles.includesAllIds(Seq(admin, guest, admin)))), Vector("a1"))
      assertEquals(names(s.query[W11Account].where(_.roles.includesAllIds(Seq(admin, user)))), Vector.empty)
      assertEquals(names(s.query[W11Account].where(_.roles.includesAllIds(Nil))), Vector("a1", "a2", "a3"), "no ids: true")
      assertEquals(names(s.query[W11Account].where(a => a.roles.includesAnyId(wanted) && !a.roles.includesId(admin))), Vector("a2"))

      assertEquals(names(s.query[W11Account].where(_.roles.hasNone)), Vector("a3"))
      assertEquals(names(s.query[W11Account].where(_.roles.hasAny)), Vector("a1", "a2"))
      assertEquals(names(s.query[W11Account].where(a => exists(a.roles.each.get.name === "guest"))), Vector("a1"))
      assertEquals(names(s.query[W11Account].where(a => exists(a.keys.each.roles.each.get.name === "user"))), Vector("a1"))
      assertEquals(names(s.query[W11Account].where(a => !a.memberships.hasAny && a.roles.hasAny)), Vector("a2"))
      val walk = intercept[MappingException](s.query[W11Account].where(a => a.roles.each.get.name === "x").list)
      assert(walk.getMessage.contains("needs exists"), walk.getMessage)

    // another writer changed the root since it was loaded: its links would mix two states
    on.session:
      val s = Session.current
      val a = s.get[W11Account](a2)
      on.session { val o = Session.current.get[W11Account](a2); o.name.set("a2 renamed"); Session.current.save(o) }
      intercept[StaleAggregate](a.roles.snapshot)
    // a read-only session takes the links as they are now (D-S4, WP16)
    on.readOnlySession:
      val a = Session.current.get[W11Account](a2)
      on.session { val o = Session.current.get[W11Account](a2); o.name.set("a2 renamed again"); Session.current.save(o) }
      assertEquals(a.roles.snapshot.size, 1)

    // an empty reference is refused; a linked target stays; the owner's links go with it
    on.session:
      val s = Session.current
      val a = s.get[W11Account](a3)
      a.roles.add(Ref.empty[W11Role])
      intercept[IllegalArgumentException](s.save(a))
    on.session(intercept[StillReferenced](Session.current.delete(Session.current.get[W11Role](admin))))
    on.session:
      val s = Session.current
      val a = s.get[W11Account](a1)
      a.keys.clear()
      s.save(a)
    assertEquals(q("select count(*) from wp11_key_roles").head, "0", "the key's links with the key")
    on.session(Session.current.delete(Session.current.get[W11Account](a1)))
    assertEquals(q("select count(*) from wp11_account_roles").head, "1", "a2's only")
    assertEquals(q("select count(*) from wp11_membership").head, "0")

    // a tenant's aggregate: its links carry the tenant, another tenant's do not show
    def in(t: String) = SessionScope(tenant = Some(t))
    def tag(t: String, n: String): UUID = on.sessionIn(in(t)) { val x = W11Tag(); x.name.set(n); Session.current.save(x); x.id.get }
    val (t1, t2, t3) = (tag("a", "red"), tag("a", "blue"), tag("b", "green"))
    val doc = on.sessionIn(in("a")):
      val d = W11Doc(); d.title.set("d"); d.tags.add(Ref[W11Tag](t1)); d.tags.add(Ref[W11Tag](t2)); Session.current.save(d); d.id.get
    on.sessionIn(in("b")) { val d = W11Doc(); d.title.set("e"); d.tags.add(Ref[W11Tag](t3)); Session.current.save(d) }
    assertEquals(q("select tenant from wp11_doc_tags order by tenant").toVector, Vector("a", "a", "b"))
    on.sessionIn(in("a")):
      val s = Session.current
      assertEquals(s.get[W11Doc](doc).tags.snapshot.map(_.get.name.get).sorted, Vector("blue", "red"))
      assertEquals(s.query[W11Doc].where(_.tags.includesId(t3)).count, 0L)
      assertEquals(s.query[W11Doc].where(d => exists(d.tags.each.get.name === "red")).count, 1L)
    on.sessionIn(in("b")):
      val d = W11Doc(); d.title.set("f"); d.tags.add(Ref[W11Tag](t1)) // another tenant's tag
      intercept[OrmException](Session.current.save(d))

  test("PostgreSQL: links written with the aggregate, loaded in chunks, queried, guarded by the version, a tenant's"):
    lifecycle(db, source)

  test("SQLite: the same links"):
    onSqlite("links")(lifecycle)
