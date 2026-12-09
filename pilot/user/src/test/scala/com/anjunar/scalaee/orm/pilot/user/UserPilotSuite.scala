package com.anjunar.scalaee.orm.pilot.user

import java.time.{LocalDate, LocalDateTime}
import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.pilot.user.platform.{Media, TenantTransaction}
import com.anjunar.scalaee.orm.pilot.user.security.{FlowPurpose, FlowToken, RegistrationRetentionWorker}
import com.anjunar.scalaee.reflection.Reflection

/** The second pilot (pilot/README.md, A-O7) against the laboratory: the user feature's aggregate, its queries per site,
  * the administration under locks, the flow tokens and the registration retention's worker. Database `orm_pilot_user`.
  */
class UserPilotSuite extends munit.FunSuite:
  private val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
  private var source: JdbcSource = null
  private var db: Database       = null
  private val roots              = Seq(Reflection.of[Media], Reflection.of[Role], Reflection.of[User], Reflection.of[FlowToken])

  override def beforeAll(): Unit =
    val admin = new JdbcSource(server + "postgres?user=postgres")
    val c     = admin.lease()
    if c.query("select datname from pg_database where datname = 'orm_pilot_user'", Nil).isEmpty then
      c.query("create database orm_pilot_user", Nil)
    c.release(false)
    admin.close()
    source = new JdbcSource(server + "orm_pilot_user?user=postgres")
    db = new Database(source)
    sql("""drop table if exists "Shop#Order"""")
    db.recreateSchema(roots*)
    // A table of another feature that references accounts, restrictively: the retention must leave such accounts alone
    sql("""create table "Shop#Order" (id uuid primary key, buyer_id uuid not null references "Core#User" (id))""")

  override def afterAll(): Unit = source.close()

  private def sql(text: String, params: String*): Vector[String | Null] =
    val c = source.lease()
    try c.query(text, params) finally c.release(false)

  private def scope(tenant: String) = SessionScope(Some(tenant), None)

  /** The site's four roles, as the application seeds them. */
  private def roles(tenant: String): Unit = db.sessionIn(scope(tenant)):
    for n <- Seq(UserAdministration.Administrator, UserAdministration.Member, UserAdministration.Guest, UserAdministration.Newsletter) do
      val r = Role(); r.name.set(n); r.description.set(s"The role $n"); Session.current.save(r)

  private def role(name: String)(using Session): Ref[Role] = Ref[Role](Role.named(name).id.get)

  /** An account with one address and one credential of the given kind, holding the given roles. */
  private def account(nick: String, mail: String, credential: Credential, roleNames: String*)(using s: Session): User =
    val u = User(); u.nickName.set(nick)
    val e = EMail(); e.value.set(mail)
    roleNames.foreach(n => credential.roles.add(role(n)))
    e.credentials.add(credential)
    u.emails.add(e)
    Session.current.save(u)
    u

  private def password(p: String = "secret-password") = { val c = PasswordCredential(); c.password.set(p); c }
  private def passkey(id: String) =
    val c = WebAuthnCredential(); c.credentialId.set(id); c.publicKey.set("public".getBytes("UTF-8")); c.publicKeyAlgorithm.set(Some(-7L))
    c.aaguid.set(UUID.randomUUID()); c
  private def twitch(id: String) = { val c = TwitchCredential(); c.twitchUserId.set(id); c }

  test("the aggregate: an account with its profile, address and three kinds of credentials"):
    roles("site-a")
    val id = db.sessionIn(scope("site-a")):
      val s = Session.current
      val u = account(" Ada ", "ada@example.org", password(), UserAdministration.Member)
      val second = EMail(); second.value.set("ada@twitch.example"); second.credentials.add(twitch("tw-1"))
      second.credentials.add(passkey("pk-1"))
      u.emails.add(second)
      val info = UserInfo(); info.firstName.set("Ada"); info.lastName.set("Lovelace"); info.birthDate.set(LocalDate.of(1815, 12, 10))
      u.info.set(Some(info))
      val a = Address(); a.street.set("Hauptstraße"); a.number.set("1"); a.zipCode.set("10115"); a.country.set("DE")
      u.address.set(Some(a))
      u.membershipRoles.add(role(UserAdministration.Newsletter))
      Session.current.save(u)
      assertEquals(u.nickNameKey.get, "ada", "the lifecycle callback's work, a BeforeSave (WP14, A-O5)")
      assert(u.created.get.isAfter(platform.AbstractGlobalEntity.Never), "created filled by the database and read back")
      u.id.get
    db.sessionIn(scope("site-a")):
      val s = Session.current
      val u = s.get[User](id)
      assertEquals(u.info.get.map(_.birthDate.get), Some(LocalDate.of(1815, 12, 10)))
      assertEquals(u.address.get.map(_.street.get), Some("Hauptstraße"))
      assertEquals(UserAdministration.signInMethods(u), Seq("Passkey", "Password", "Twitch"))
      assertEquals(UserAdministration.credentials(u).map(_.getClass.getSimpleName).sorted,
        Seq("PasswordCredential", "TwitchCredential", "WebAuthnCredential"))
      assertEquals(UserAdministration.roleNames(u), Seq(UserAdministration.Newsletter, UserAdministration.Member).sorted)
      assertEquals(UserAdministration.status(u), UserAdministration.Status.Active)
      val pk = UserAdministration.credentials(u).collectFirst { case c: WebAuthnCredential => c }.get
      assertEquals((pk.publicKeyAlgorithm.get, pk.counter.get), (Some(-7L), None))
      assertEquals(User.findByNickName("  ADA").map(_.id.get), Some(id))
      assert(User.nickNameTaken("ada"))
      assert(!User.nickNameTaken("ada", except = Some(u)))
      // removing an address removes its credentials (owned, two levels)
      u.emails.removeIf(_.value.get == "ada@twitch.example")
      Session.current.save(u)
    assertEquals(sql("""select dtype from "Core#Credential" c join "Core#Email" e on e.id = c.email_id where e.user_id = $1::uuid""", id.toString),
      Vector("PasswordCredential"))

  test("the application's queries, per site"):
    roles("site-b"); roles("site-c")
    val (mediaId, thumbId) = db.sessionIn(scope("site-b")):
      val s = Session.current
      val thumb = Media(); thumb.name.set("t.jpg"); Session.current.save(thumb)
      val m = Media(); m.name.set("m.jpg"); m.thumbnail.set(Ref.of(thumb)); m.data.set(Deferred.of(Array[Byte](1, 2, 3))); Session.current.save(m)
      val admin = account("Boss", "boss@example.org", password(), UserAdministration.Administrator)
      admin.image.set(Ref.of(m)); Session.current.save(admin)
      account("Bob", "Bob@Example.org", passkey("pk-b"), UserAdministration.Member)
      val l = account("Locked", "locked@example.org", twitch("tw-b"), UserAdministration.Administrator)
      UserAdministration.lock(l); Session.current.save(l)
      (m.id.get, thumb.id.get)
    db.sessionIn(scope("site-c")):
      account("Carol", "carol@example.org", passkey("pk-c"), UserAdministration.Administrator)
    db.sessionIn(scope("site-b")):
      val s = Session.current
      assertEquals(User.countLocked(true), 1L)
      assertEquals(User.countLocked(false), 2L)
      assertEquals(UserAdministration.activeAdministrators(), 1L, "the locked one does not count, nor site-c's")
      assertEquals(Credential.countByRole(UserAdministration.Administrator), 2L)
      assert(WebAuthnCredential.registered("pk-b"))
      assert(!WebAuthnCredential.registered("pk-c"), "another site's passkey: the owned table is read through the site (F-UP11)")
      assertEquals(TwitchCredential.byTwitchId("tw-b").map(_._1.nickName.get), Some("Locked"))
      assertEquals(PasswordCredential.uniqueForReset(" BOSS@example.org").map(_._1.nickName.get), Some("Boss"))
      assertEquals(WebAuthnCredential.forSignIn("pk-b", "bob@example.org").map(_._1.nickName.get), Some("Bob"))
      assertEquals(WebAuthnCredential.forSignIn("pk-b", "boss@example.org"), None, "only the address it is bound to")
      assertEquals(EMail.findCanonical(" bob@EXAMPLE.org ").map(_._2.value.get), Some("Bob@Example.org"))
      assertEquals(User.imageOwners(thumbId).map(_.nickName.get), Vector("Boss"))
      assertEquals(User.imageOwners(mediaId).map(_.nickName.get), Vector("Boss"))
      assert(User.referencesMedia(s.get[Media](mediaId)))
      val img = s.get[Media](mediaId)
      assert(!img.data.get.isLoaded, "a medium is read without its bytes (F-C4-1, WP12b)")
      assertEquals(img.data.get.get.toSeq, Seq[Byte](1, 2, 3))
      assertEquals(img.previewData.get, None)
    db.sessionIn(scope("site-c")):
      assertEquals(WebAuthnCredential.findByEmail("carol@example.org").map(_.credentialId.get), Vector("pk-c"))
      assertEquals(TwitchCredential.byTwitchId("tw-b"), None)
    // without a declaration, a sql"…" that names an owned table of a site's aggregate is refused in a site's session
    db.sessionIn(scope("site-b")):
      intercept[Exception](Session.current.rows(sql"""select count(*) as n from "Core#Credential""""))

  test("the administration, under locks"):
    roles("site-d")
    val (a, b) = db.sessionIn(scope("site-d")):
      (account("Anna", "anna@example.org", password(), UserAdministration.Administrator).id.get,
       account("Bert", "bert@example.org", passkey("pk-d"), UserAdministration.Guest).id.get)
    TenantTransaction(db, "site-d"):
      val s = Session.current
      val anna = s.get[User](a); val bert = s.get[User](b)
      assertEquals(UserAdministration.status(bert), UserAdministration.Status.Unconfirmed)
      UserAdministration.confirm(bert)
      assertEquals(UserAdministration.status(bert), UserAdministration.Status.Active)
      UserAdministration.grantAdministrator(bert)
      Session.current.save(bert)
      assertEquals(UserAdministration.protectedFromDemotion(anna, Some(anna)).map(_.take(11)), Some("You cannot "))
      assertEquals(UserAdministration.protectedFromDemotion(anna, Some(bert), lockForMutation = true), None, "two administrators")
      // the role row is locked until the commit: another connection cannot take it
      val other = source.lease()
      try
        other.begin()
        val e = intercept[Exception](other.query("""select id from "Core#Role" where name = 'Administrator' and tenant = 'site-d' for update nowait""", Nil))
        assert(e.getMessage.contains("55P03") || e.getMessage.toLowerCase.contains("lock"), e.getMessage)
      finally other.release(true)
    db.sessionIn(scope("site-d")):
      val s = Session.current
      val bert = s.get[User](b)
      assertEquals(UserAdministration.credentials(bert).map(_.authenticationVersion.get), Seq(2L), "two changes ended its sessions twice")
      UserAdministration.revokeAdministrator(bert); Session.current.save(bert)
      assertEquals(UserAdministration.roleNames(bert), Seq(UserAdministration.Member))
      val anna = s.get[User](a)
      assertEquals(UserAdministration.protectedFromDemotion(anna, Some(bert)), Some("The last active administrator must stay"))

  test("flow tokens: redeemed once, until they expire"):
    roles("site-e"); roles("site-f")
    val now = LocalDateTime.parse("2026-12-08T12:00:00")
    val (uid, cid) = db.sessionIn(scope("site-e")):
      val u = account("Eve", "eve@example.org", password(), UserAdministration.Guest)
      val c = UserAdministration.credentials(u).head
      Session.current.save(FlowToken.issue(FlowPurpose.PasswordReset, u, c, "link-secret", now))
      Session.current.save(FlowToken.issue(FlowPurpose.EmailConfirmation, u, c, "123456", now))
      Session.current.save(FlowToken.issue(FlowPurpose.EmailConfirmation, u, c, "654321", now.minusSeconds(3 * 86400)))
      (u.id.get, c.id.get)
    db.sessionIn(scope("site-f")):
      val u = account("Fay", "fay@example.org", password(), UserAdministration.Guest)
      Session.current.save(FlowToken.issue(FlowPurpose.EmailConfirmation, u, UserAdministration.credentials(u).head, "123456", now))
    db.sessionIn(scope("site-e")):
      val s = Session.current
      val hash = security.FlowSecrets.hash("123456")
      assert(FlowToken.confirmationForRecipient(hash, " EVE@example.org", now, None))
      assert(FlowToken.confirmationForRecipient(hash, "eve@example.org", now, Some(cid)))
      assert(!FlowToken.confirmationForRecipient(hash, "fay@example.org", now, None), "another site's recipient")
      assert(FlowToken.currentByHash(FlowPurpose.EmailConfirmation, hash, now))
      assertEquals(FlowToken.redeem(FlowPurpose.PasswordReset, "link-secret", now).map((u, c) => (u.id.get, c.id.get)), Some((uid, cid)))
      assertEquals(FlowToken.redeem(FlowPurpose.PasswordReset, "link-secret", now), None, "once")
      assertEquals(FlowToken.redeem(FlowPurpose.EmailConfirmation, "123456", now.plusSeconds(3 * 86400)), None, "expired")
      val c = UserAdministration.credentials(s.get[User](uid)).head
      FlowToken.revoke(FlowPurpose.EmailConfirmation, c, now)
      assert(!FlowToken.redeem(FlowPurpose.EmailConfirmation, c, "123456", now), "revoked")
      assertEquals(FlowToken.expiredConfirmationIds(now, 10).size, 1)
      assertEquals(FlowToken.removeExpiredConfirmations(now, 10), 1)
      FlowToken.removeForCredentials(Seq(c))
      assertEquals(s.query[FlowToken].count, 0L)
    db.sessionIn(scope("site-f"))(assertEquals(Session.current.query[FlowToken].count, 1L, "the other site's token stays"))

  test("the registration retention's worker: dry run, protected accounts, deletion"):
    roles("site-g")
    val now = LocalDateTime.now()
    val (expired, referenced, fresh, member) = db.sessionIn(scope("site-g")):
      def reg(n: String) =
        val u = account(n, s"$n@example.org", password(), UserAdministration.Guest)
        Session.current.save(FlowToken.issue(FlowPurpose.EmailConfirmation, u, UserAdministration.credentials(u).head, n, now.minusSeconds(3 * 86400)))
        u.id.get
      (reg("old"), reg("bought"), reg("new"), account("member", "member@example.org", password(), UserAdministration.Member).id.get)
    // `created` is the database's (A-O5): age three of them by hand
    for id <- Seq(expired, referenced, member) do
      sql("""update "Core#User" set created = now() - interval '3 days' where id = $1::uuid""", id.toString)
    sql("""insert into "Shop#Order" values (gen_random_uuid(), $1::uuid)""", referenced.toString)
    val dry = RegistrationRetentionWorker(db, "dry-run").runTenant("site-g", now)
    assertEquals((dry.accounts, dry.protectedAccounts, dry.expiredConfirmationTokens), (1, 1, 3), "one eligible, one protected, three expired confirmation tokens")
    var cancelled = Vector.empty[UUID]
    val done = RegistrationRetentionWorker(db, "delete", c => cancelled :+= c.id.get).runTenant("site-g", now)
    assertEquals((done.accounts, done.protectedAccounts, done.expiredConfirmationTokens), (1, 1, 2), "the deleted account's token went with it")
    assertEquals(cancelled.size, 1)
    db.sessionIn(scope("site-g")):
      val s = Session.current
      assertEquals(s.find[User](expired), None)
      assertEquals(Seq(referenced, fresh, member).map(s.find[User](_).isDefined), Seq(true, true, true))
    assertEquals(sql("""select count(*) from "Core#Email" where user_id = $1::uuid""", expired.toString), Vector("0"), "owned rows went with it")

  test("the schema keeps the application's names and stable ids, and shows where it cannot"):
    val schema = db.schema(roots*)
    val user   = schema.table("Core#User").get
    assertEquals(user.id, Some("6cc275af"))
    assertEquals(user.column("membership_roles"), None, "a link table (WP11), as in the application")
    assertEquals(schema.table("Core#UserMembership").get.columns.map(_.name), Vector("tenant", "user_id", "role_id"),
      "the application's names; the tenant column is the ORM's (8.1), Hibernate's table has none")
    assertEquals(schema.table("Core#Credential_Core#Role").get.columns.map(_.name), Vector("tenant", "Credential_id", "roles_id"))
    assertEquals(user.column("created").map(_.sqlType), Some("timestamp without time zone"), "as in the application (WP12, F-UP1)")
    val credential = schema.table("Core#Credential").get
    assertEquals(credential.column("email_id").isDefined, true, "as in the application, named by @Column (WP19, F-UP8)")
    assertEquals(credential.column("public_key").map(_.sqlType), Some("bytea"), "as in the application (WP12, F-UP4)")
    assertEquals(schema.table("Core#UserInfo").get.column("user_id").isDefined, true, "info_id on the user in the application (F-UP15)")
    val diff = com.anjunar.scalaee.orm.schema.SchemaDiff(schema, com.anjunar.scalaee.orm.schema.Catalog.read(source))
    assertEquals(diff, Vector.empty, "the database as derived")
    // the application's six unique keys and two composite indexes, by the database's names (WP13, F-UP6); not the
    // tenant key (8.1) and a one-to-one owner's (3.1)
    val keys = schema.tables.flatMap(t => t.constraints.filter(_.kind == com.anjunar.scalaee.orm.core.ConstraintKind.Unique)
      .filterNot(k => k.columns == Vector("tenant", "id") || k.columns == Vector("user_id")).map(k => s"${k.name} (${k.columns.mkString(", ")})")).sorted
    assertEquals(keys, Vector(
      "Core#Credential_tenant_credential_id_key (tenant, credential_id)",
      "Core#Credential_tenant_google_subject_key (tenant, google_subject)",
      "Core#Credential_tenant_twitch_user_id_key (tenant, twitch_user_id)",
      "Core#Email_tenant_value_key (tenant, value)",
      "Core#Role_tenant_name_key (tenant, name)",
      "Core#User_tenant_nick_name_key_key (tenant, nick_name_key)"))
    assertEquals(schema.table("Security#FlowToken").get.indexes.map(i => s"${i.name} (${i.columns.mkString(", ")})").sorted, Vector(
      "Security#FlowToken_credential_id_idx (tenant, credential_id)", // the key of @References (WP19, D-S1), led by the tenant
      "Security#FlowToken_credential_id_purpose_idx (credential_id, purpose)",
      "Security#FlowToken_purpose_secret_hash_idx (purpose, secret_hash)",
      "Security#FlowToken_user_id_idx (tenant, user_id)"))
    assertEquals(user.column("nick_name").map(_.sqlType), Some("character varying(80)"), "@Column(length) as in the application")
    assertEquals((user.column("id").flatMap(_.id), user.column("version").flatMap(_.id)), (Some("0060340f"), Some("00917c88")),
      "the inherited columns' stable ids (F-UP7)")
    // a violated key names it, as the database has it
    db.sessionIn(scope("site-k")):
      val r = Role(); r.name.set("Twice"); Session.current.save(r)
    assertEquals(intercept[UniqueViolation](db.sessionIn(scope("site-k")) { val r = Role(); r.name.set("Twice"); Session.current.save(r) }).constraint,
      "Core#Role_tenant_name_key")
    // an index the operator adds is drift unless the diff keeps it (WP13, F-UP6)
    sql("""create index ops_user_locked on "Core#User" (locked)""")
    val withExtra = com.anjunar.scalaee.orm.schema.Catalog.read(source)
    sql("""drop index ops_user_locked""")
    assertEquals(com.anjunar.scalaee.orm.schema.SchemaDiff(schema, withExtra).map(_.toString), Vector("UNSAFE drop index Core#User.ops_user_locked"))
    assertEquals(com.anjunar.scalaee.orm.schema.SchemaDiff(schema, withExtra, keepExtraIndexes = true), Vector.empty)
