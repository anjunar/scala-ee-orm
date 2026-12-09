package com.anjunar.scalaee.orm.pilot.user

import java.security.MessageDigest
import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.Mapping.quote
import com.anjunar.scalaee.orm.ddl.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.pilot.user.platform.Media
import com.anjunar.scalaee.orm.pilot.user.security.FlowToken
import com.anjunar.scalaee.reflection.Reflection

/** WP18 (A-O6): the user pilot's move from the stack's Hibernate schema to the ORM's, rehearsed on the laboratory's
  * copy of `stack_hibernate` (schema only, made by the stack's `LaboratorySchema`), cut to the pilot's tables and given
  * synthetic rows. Never on real data: that needs the owner's yes (E2).
  */
class Wp18Suite extends munit.FunSuite:

  // each test copies a database from the template (up to three times); under another session's load that took 34 s,
  // past munit's 30 s default, while it takes 5 to 11 s alone
  override val munitTimeout = scala.concurrent.duration.Duration(120, "s")
  private val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
  private val roots  = Seq(Reflection.of[Media], Reflection.of[Role], Reflection.of[User], Reflection.of[FlowToken])
  private val Copy   = "stack_wp18"

  private def admin(sql: String*): Unit =
    val a = new JdbcSource(server + "postgres?user=postgres")
    val c = a.lease()
    try sql.foreach(s => c.query(s, Nil))
    finally { c.release(false); a.close() }

  private val ids = Map(
    "r1" -> "10000000-0000-0000-0000-000000000001", "r2" -> "10000000-0000-0000-0000-000000000002",
    "u1" -> "20000000-0000-0000-0000-000000000001", "u2" -> "20000000-0000-0000-0000-000000000002",
    "i1" -> "30000000-0000-0000-0000-000000000001", "i2" -> "30000000-0000-0000-0000-000000000002",
    "i3" -> "30000000-0000-0000-0000-000000000003",
    "a1" -> "40000000-0000-0000-0000-000000000001",
    "e1" -> "50000000-0000-0000-0000-000000000001", "e2" -> "50000000-0000-0000-0000-000000000002",
    "c1" -> "60000000-0000-0000-0000-000000000001", "c2" -> "60000000-0000-0000-0000-000000000002",
    "m1" -> "70000000-0000-0000-0000-000000000001", "m2" -> "70000000-0000-0000-0000-000000000002",
    "t1" -> "80000000-0000-0000-0000-000000000001")
  private def id(k: String) = s"'${ids(k)}'::uuid"

  private val image   = Array.tabulate[Byte](70000)(i => (i * 31 + 7).toByte) // more than one page of pg_largeobject
  private val preview = Array[Byte](1, 2, 3, 0, -1)
  private def hex(b: Array[Byte]) = b.map(x => f"${x & 0xff}%02x").mkString

  /** A fresh copy of the stack's Hibernate schema with the pilot's tables only, and synthetic rows of two sites. */
  private def copy(extra: Seq[String] = Nil): (JdbcSource, Database) =
    admin(s"drop database if exists $Copy with (force)", s"create database $Copy template stack_hibernate")
    val source = new JdbcSource(server + s"$Copy?user=postgres")
    val db     = new Database(source)
    val keep   = db.schema(roots*).tables.map(_.name).toSet
    val c      = source.lease()
    def q(s: String) = c.query(s, Nil)
    try
      for t <- q("select table_name::text from information_schema.tables where table_schema = 'public'").map(_.nn) if !keep(t) do
        q(s"drop table if exists ${quote(t)} cascade")
      val now = "timestamp '2026-12-01 10:00:00'"
      q(s"""insert into "Core#Role" (id, created, modified, version, tenant, description, name) values
           (${id("r1")}, $now, $now, 0, 'site-a', 'members', 'User'), (${id("r2")}, $now, $now, 0, 'site-b', 'members', 'User')""")
      q(s"""insert into "Core#Media" (dtype, id, created, modified, version, tenant, content_type, data, name, restricted_profile_image, preview_content_type, preview_data) values
           ('Media', ${id("m1")}, $now, $now, 0, 'site-a', 'image/png', lo_from_bytea(0, '\\x${hex(image)}'), 'me.png', false, 'image/png', lo_from_bytea(0, '\\x${hex(preview)}'))""")
      // a second row that shares the first one's large object, as a copied medium may
      q(s"""insert into "Core#Media" (dtype, id, created, modified, version, tenant, content_type, data, name, restricted_profile_image) select
           'Media', ${id("m2")}, $now, $now, 0, 'site-a', 'image/png', data, 'copy.png', false from "Core#Media" where id = ${id("m1")}""")
      q(s"""insert into "Core#UserInfo" (id, created, modified, version, tenant, birth_date, first_name, last_name) values
           (${id("i1")}, $now, $now, 3, 'site-a', date '1990-05-04', 'Ada', 'Lovelace'), (${id("i2")}, $now, $now, 1, 'site-b', date '1985-01-02', 'Alan', 'Turing')""")
      q(s"""insert into "Core#Address" (id, created, modified, version, tenant, country, number, street, zip_code) values
           (${id("a1")}, $now, $now, 0, 'site-a', 'DE', '7', 'Hauptstraße', '10115')""")
      q(s"""insert into "Core#User" (id, created, modified, version, tenant, locked, nick_name, nick_name_key, address_id, image_id, info_id) values
           (${id("u1")}, $now, $now, 5, 'site-a', false, 'Ada', 'ada', ${id("a1")}, ${id("m1")}, ${id("i1")}),
           (${id("u2")}, $now, $now, 2, 'site-b', false, 'Alan', 'alan', null, null, ${id("i2")})""")
      q(s"""insert into "Core#Email" (id, created, modified, version, tenant, value, user_id) values
           (${id("e1")}, $now, $now, 0, 'site-a', 'ada@example.org', ${id("u1")}), (${id("e2")}, $now, $now, 0, 'site-b', 'alan@example.org', ${id("u2")})""")
      q(s"""insert into "Core#Credential" (dtype, id, created, modified, version, tenant, authentication_version, password, email_id) values
           ('PasswordCredential', ${id("c1")}, $now, $now, 0, 'site-a', 1, 'hash-1', ${id("e1")}),
           ('PasswordCredential', ${id("c2")}, $now, $now, 0, 'site-b', 1, 'hash-2', ${id("e2")})""")
      q(s"""insert into "Core#Credential_Core#Role" ("Credential_id", roles_id) values (${id("c1")}, ${id("r1")}), (${id("c2")}, ${id("r2")})""")
      q(s"""insert into "Core#UserMembership" (user_id, role_id) values (${id("u1")}, ${id("r1")})""")
      q(s"""insert into "Security#FlowToken" (id, created, modified, version, tenant, expires_at, purpose, secret_hash, credential_id) values
           (${id("t1")}, $now, $now, 0, 'site-a', timestamp '2026-12-02 10:00:00', 'PasswordReset', 'h', ${id("c1")})""")
      extra.foreach(q)
    finally c.release(false)
    (source, db)

  private val hooks = Seq(
    HibernateMove.ownedToOne("wp18-user-info", "Core#User", "info_id", "Core#UserInfo", "user_id"),
    HibernateMove.ownedToOne("wp18-user-address", "Core#User", "address_id", "Core#Address", "user_id"),
    HibernateMove.linkTenant("wp18-credential-roles", "Core#Credential_Core#Role", "Credential_id", "Core#Credential"),
    HibernateMove.linkTenant("wp18-memberships", "Core#UserMembership", "user_id", "Core#User"),
    HibernateMove.largeObjects("wp18-media-bytes", "Core#Media", Seq("data", "preview_data")))

  /** What the move drops: Hibernate's audit columns of the owned tables (an owned entity has none in the ORM, 3.1) and
    * the owner's keys of its owned to-ones.
    */
  private val drops = Set(
    "drop:Core#User.address_id", "drop:Core#User.info_id") ++
    Seq("Core#Address", "Core#Credential", "Core#Email", "Core#UserInfo").flatMap(t => Seq("created", "modified", "version").map(c => s"drop:$t.$c"))
  private val unlinks = Set("unlink:Core#Media.data", "unlink:Core#Media.preview_data")

  private def one(source: JdbcSource, sql: String): String =
    val c = source.lease()
    try String.valueOf(c.query(sql, Nil).head)
    finally c.release(false)

  test("the move: the Hibernate schema adopted, then the pilot's model with the recipes; the ORM reads every row"):
    val (source, db) = copy()
    try
      val m = new DdlManager(db)
      assertEquals(m.adoptLive().status, MigrationStatus.Adopted)
      val plan = m.preview(MigrationOptions(hooks = hooks), roots*)
      assertEquals(plan.ops.flatMap(_.approval).toSet, drops)
      assertEquals(plan.blockers.filter(_.contains("approval")).toSet,
        (drops.map("needs the approval " + _) ++ unlinks.map(u => s"hook wp18-media-bytes needs the approval $u")))
      assertEquals(plan.blockers.filterNot(_.contains("approval")), Vector.empty)
      val done = m.migrate(MigrationOptions(approvals = drops ++ unlinks, hooks = hooks), roots*)
      assertEquals((done.status, done.revision), (MigrationStatus.Migrated, 2))
      assertEquals(m.steps().map(_._2).toSet, hooks.map("hook " + _.id).toSet)
      assertEquals(m.drift(), Vector.empty)
      // the moved values, by SQL
      assertEquals(one(source, s"""select user_id::text from "Core#UserInfo" where id = ${id("i2")}"""), ids("u2"))
      assertEquals(one(source, s"""select string_agg(tenant, ',' order by tenant) from "Core#Credential_Core#Role""""), "site-a,site-b")
      assertEquals(one(source, "select count(*) from pg_largeobject_metadata"), "0")
      assertEquals(one(source, s"""select count(*) from information_schema.columns where table_name = 'Core#Media' and column_name like '%#old'"""), "0")
      // and through the ORM, each site in its own session
      db.sessionIn(SessionScope(Some("site-a"), None)):
        val s = Session.current
        val u = s.get[User](UUID.fromString(ids("u1")))
        assertEquals((u.version.get, u.nickName.get), (5L, "Ada"))
        assertEquals(u.info.get.map(i => (i.firstName.get, i.birthDate.get.toString)), Some(("Ada", "1990-05-04")))
        assertEquals(u.address.get.map(_.street.get), Some("Hauptstraße"))
        val e = u.emails.iterator.next()
        assertEquals(e.value.get, "ada@example.org")
        val cred = e.credentials.iterator.next()
        assertEquals((cred.getClass.getSimpleName, cred.roles.iterator.next().id), ("PasswordCredential", Some(UUID.fromString(ids("r1")))))
        assertEquals(u.membershipRoles.iterator.map(r => r.id).toVector, Vector(Some(UUID.fromString(ids("r1")))))
        val img = u.image.get.get
        val bytes = img.data.get.get
        assertEquals((bytes.length, MessageDigest.getInstance("SHA-256").digest(bytes).toSeq),
          (image.length, MessageDigest.getInstance("SHA-256").digest(image).toSeq))
        assertEquals(img.previewData.get.map(_.get.toSeq), Some(preview.toSeq))
        assertEquals(s.get[Media](UUID.fromString(ids("m2"))).data.get.get.length, image.length, "a shared large object copied into each row")
        // and the ORM writes the moved aggregate
        u.info.get.foreach(_.lastName.set("King"))
        s.save(u)
      db.sessionIn(SessionScope(Some("site-b"), None)):
        val u = Session.current.get[User](UUID.fromString(ids("u2")))
        assertEquals((u.info.get.map(_.firstName.get), u.address.get), (Some("Alan"), None))
      assertEquals(one(source, s"""select last_name from "Core#UserInfo" where id = ${id("i1")}"""), "King")
    finally source.close()

  test("refused and rolled back: two owners name one child, or a child has none; unlinking needs its approval"):
    def refused(extra: String*)(expected: String): Unit =
      val (source, db) = copy(extra)
      try
        val m = new DdlManager(db)
        m.adoptLive()
        val e = intercept[IllegalStateException](m.migrate(MigrationOptions(approvals = drops ++ unlinks, hooks = hooks), roots*))
        assert(e.getMessage.contains(expected), e.getMessage)
        assertEquals(m.history().size, 1, "nothing recorded")
        assertEquals(one(source, s"""select count(*) from "Core#User" where info_id is not null"""), "2", "nothing changed")
        assert(one(source, "select count(*) from pg_largeobject_metadata") != "0", "the large objects stay")
      finally source.close()
    // Hibernate's schema has a unique key on the owner's column; without it (another schema), the hook's own check
    refused("""alter table "Core#User" drop constraint "Core#User_info_id_key"""",
      s"""update "Core#User" set info_id = ${id("i1")} where id = ${id("u2")}""")("named by more than one owner")
    refused(s"""insert into "Core#UserInfo" (id, version, tenant, birth_date, first_name, last_name) values (${id("i3")}, 0, 'site-a', date '2000-01-01', 'No', 'Owner')""")(
      "have no owner in Core#User.info_id")
    val (source, db) = copy()
    try
      val m = new DdlManager(db)
      m.adoptLive()
      val e = intercept[MigrationRefused](m.migrate(MigrationOptions(approvals = drops, hooks = hooks), roots*))
      assert(e.plan.blockers.contains("hook wp18-media-bytes needs the approval unlink:Core#Media.data"), e.plan.toString)
      val kept = m.migrate(MigrationOptions(approvals = drops,
        hooks = hooks.init :+ HibernateMove.largeObjects("wp18-media-bytes-kept", "Core#Media", Seq("data", "preview_data"), unlink = false)), roots*)
      assertEquals(kept.status, MigrationStatus.Migrated)
      assertEquals(one(source, "select count(*) from pg_largeobject_metadata"), "2", "without unlink the objects stay for vacuumlo")
    finally source.close()

  override def afterAll(): Unit = admin(s"drop database if exists $Copy with (force)")