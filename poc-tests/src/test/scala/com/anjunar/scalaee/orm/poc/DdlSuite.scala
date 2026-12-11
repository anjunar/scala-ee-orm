package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.ddl.{Backfill, DdlBackend, DdlManager, Fill, HistoryBroken, Hook, MigrationOptions, MigrationRefused, MigrationStatus, Model, Planner}
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** The ORM DDL manager (14.6) on one database: the same migrations of `ddl_note` through its four versions. */
abstract class DdlCases extends munit.FunSuite:
  protected def source: ConnectionSource
  protected def db: Database
  protected def backend: DdlBackend

  protected def sql(text: String): Vector[String | Null] =
    val c = source.lease()
    try c.query(text, Nil) finally c.release(false)

  private def clean(): Unit =
    sql(db.dialect.dropTable("ddl_note")); sql(db.dialect.dropTable(DdlManager.History))

  private val v1 = Reflection.of[NoteV1]
  private val v2 = Reflection.of[NoteV2]
  private val v3 = Reflection.of[NoteV3]
  private val v4 = Reflection.of[NoteV4]

  test("the model: canonical JSON, a fingerprint that is SHA-256 of it, read back equal"):
    val s = db.schema(v1)
    assertEquals(Model.decode(Model.encode(s)), s)
    assertEquals(com.anjunar.scalaee.orm.ddl.Sha256.hex("abc"), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
    val plan = Planner(db.schema(v1), db.schema(v2))
    assertEquals(plan.ops.map(_.describe).toSet, Set(
      "rename column ddl_note.text to body", "change type of ddl_note.stamp from integer to bigint",
      "set not null ddl_note.extra", "add column ddl_note.tag text", "create index ddl_note_tag_idx on ddl_note",
      "drop column ddl_note.gone"))

  test("create, no change, a refusal for an unapproved drop, the migration with its approval"):
    clean()
    val m = new DdlManager(db, backend)
    assertEquals(m.migrate(v1).status, MigrationStatus.Created)
    assertEquals(m.migrate(v1).status, MigrationStatus.NoChange)
    val ids = db.session:
      val s = Session.current
      (1 to 3).map { i => val n = NoteV1(); n.text.set(s"kept $i"); n.stamp.set(7); n.extra.set(Some("x")); n.gone.set(Some("g")); s.save(n); n.id.get }
    val blocked = intercept[MigrationRefused](m.migrate(v2))
    assert(blocked.plan.blockers.exists(_.contains("drop:ddl_note.gone")), blocked.plan.toString)
    assertEquals(m.history().size, 1)
    val plan = m.migrate(MigrationOptions(approvals = Set("drop:ddl_note.gone")), v2)
    assertEquals((plan.status, plan.revision), (MigrationStatus.Migrated, 2))
    db.session:
      val n = Session.current.get[NoteV2](ids.head)
      assertEquals((n.body.get, n.stamp.get, n.extra.get, n.tag.get), ("kept 1", 7L, "x", None))
      n.stamp.set(Long.MaxValue); n.tag.set(Some("t")); Session.current.save(n)
    db.session:
      assertEquals(Session.current.query[NoteV2].where(n => n.tag === Some("t")).list.map(_.stamp.get), Vector(Long.MaxValue))
    assertEquals(m.migrate(v2).status, MigrationStatus.NoChange)

  test("blocked: a required column for a table with rows; a refused type; a cache is discarded instead"):
    val m = new DdlManager(db, backend)
    val required = intercept[MigrationRefused](m.migrate(v3))
    assert(required.plan.blockers.exists(_.contains("ddl_note.level")), required.plan.toString)
    val refused = m.preview(v4)
    assert(refused.blockers.exists(_.contains("from bigint to text")), refused.toString)
    val discarded = m.migrate(MigrationOptions(discardIfBlocked = true), v3)
    assertEquals(discarded.status, MigrationStatus.Discarded)
    assertEquals(sql("select count(*) from ddl_note").head, "0")
    assertEquals(m.history().map(_._1), Vector(1, 2, 3))

  test("a manual migration accepted by its fingerprint; a broken history; adoption"):
    val m = new DdlManager(db, backend)
    val fp = Model.fingerprint(db.schema(v4))
    sql("delete from ddl_note")
    // the manual migration to V4: stamp becomes text, level goes (the live check compares it with V4)
    sql("alter table ddl_note drop column level")
    sql("alter table ddl_note drop column stamp"); sql("alter table ddl_note add column stamp text not null default ''")
    assertEquals(m.migrate(MigrationOptions(acceptManualMigration = Some(fp)), v4).status, MigrationStatus.ManuallyMigrated)
    sql(s"update ${DdlManager.History} set model = '[]' where revision = 2")
    intercept[HistoryBroken](m.preview(v4))
    sql(db.dialect.dropTable(DdlManager.History))
    assert(m.preview(v4).blockers.exists(_.contains("without a history")))
    assertEquals(m.migrate(MigrationOptions(adoptExisting = true), v4).status, MigrationStatus.Adopted)
    assertEquals(m.history().map(_._1), Vector(1))
    clean()

  test("backfills and hooks (nulls set not null, a required column, a hook, a changed step, a hook alone, a failure); the live check"):
    clean()
    val m = new DdlManager(db, backend)
    m.migrate(v1)
    db.session:
      val s = Session.current
      val a = NoteV1(); a.text.set("alpha"); a.extra.set(Some("kept")); s.save(a)
      val b = NoteV1(); b.text.set("beta"); s.save(b)
    val approved = MigrationOptions(approvals = Set("drop:ddl_note.gone"))
    val noFill = intercept[MigrationRefused](m.migrate(approved, v2))
    assert(noFill.plan.blockers.exists(_.contains("ddl_note.extra: set not null")), noFill.plan.toString)
    val extra = Backfill("extra-from-body", "ddl_note", "extra", Fill.concat(Fill.text("was "), Fill.column("body")))
    val p2 = m.migrate(approved.copy(backfills = Seq(extra)), v2)
    assertEquals(p2.steps, Vector("backfill extra-from-body"))
    db.session:
      assertEquals(Session.current.query[NoteV2].list.map(n => n.body.get -> n.extra.get).sortBy(_._1),
        Vector("alpha" -> "kept", "beta" -> "was beta"))
    var seen = Vector.empty[String]
    val hook = Hook("level-of-alpha", "1", { ctx =>
      seen :+= s"${ctx.revision} ${ctx.previous.table("ddl_note").exists(_.columns.exists(_.name == "level"))}"
      ctx.execute(s"update ddl_note set level = 7 where body = ${ctx.placeholder(1)}", "alpha")
      ()
    })
    val level = Backfill("level-1", "ddl_note", "level", Fill.integer(1))
    val p3 = m.migrate(MigrationOptions(backfills = Seq(extra, level), hooks = Seq(hook)), v3)
    assertEquals((p3.status, p3.revision, p3.steps), (MigrationStatus.Migrated, 3, Vector("backfill level-1", "hook level-of-alpha")))
    assertEquals(seen, Vector("3 false"))
    db.session:
      assertEquals(Session.current.query[NoteV3].list.map(n => n.body.get -> n.level.get).sortBy(_._1),
        Vector("alpha" -> 7, "beta" -> 1))
    // recorded: not run again; changed: blocked; a new hook alone makes a revision
    assertEquals(m.migrate(MigrationOptions(hooks = Seq(hook)), v3).status, MigrationStatus.NoChange)
    assertEquals(seen.size, 1)
    val changed = intercept[MigrationRefused](m.migrate(MigrationOptions(hooks = Seq(hook.copy(checksum = "2"))), v3))
    assert(changed.plan.blockers.exists(_.contains("hook level-of-alpha was recorded with another checksum")), changed.plan.toString)
    val touch = Hook("touch", "1", { ctx => ctx.execute("update ddl_note set tag = 'touched'"); () })
    val alone = m.migrate(MigrationOptions(hooks = Seq(touch)), v3)
    assertEquals((alone.status, alone.revision, alone.ops), (MigrationStatus.Migrated, 4, Vector.empty))
    assertEquals(sql("select count(*) from ddl_note where tag = 'touched'").head, "2")
    assertEquals(m.steps().map(s => (s._1, s._2, s._4)), Vector((2, "backfill extra-from-body", true),
      (3, "backfill level-1", true), (3, "hook level-of-alpha", true), (4, "hook touch", true)))
    // a failing hook rolls the whole migration back
    val boom = Hook("boom", "1", { ctx => ctx.execute("update ddl_note set tag = 'lost'"); throw new IllegalStateException("boom") })
    intercept[IllegalStateException](m.migrate(MigrationOptions(hooks = Seq(boom)), v3))
    assertEquals(sql("select count(*) from ddl_note where tag = 'lost'").head, "0")
    assertEquals(m.history().size, 4)
    // the live database against the last applied model
    assertEquals(m.drift(), Vector.empty)
    sql("alter table ddl_note add column stray text")
    assertEquals(m.drift(), Vector("ddl_note.stray: the column is not in the model"))
    assert(m.preview(v3).blockers.exists(_.contains("differs from revision 4: ddl_note.stray")), m.preview(v3).toString)
    assertEquals(m.migrate(MigrationOptions(checkLive = false), v3).status, MigrationStatus.NoChange)
    sql("alter table ddl_note drop column stray")
    assertEquals(m.preview(v3).status, MigrationStatus.NoChange)
    assert(!m.preview(v3).blocked)
    // a new schema records its hooks as skipped
    clean()
    assertEquals(m.migrate(MigrationOptions(hooks = Seq(touch)), v3).steps, Vector("hook touch skipped"))
    assertEquals(m.steps().map(s => (s._2, s._4)), Vector(("hook touch", false)))
    clean()

/** On PostgreSQL 19, the laboratory's database `orm_ap0`. */
class DdlPostgresSuite extends DdlCases:
  private val url = sys.env.getOrElse("SCALA_EE_ORM_URL", "jdbc:postgresql://127.0.0.1:54329/orm_ap0?user=postgres")
  private var src: JdbcSource = null
  private var database: Database = null
  protected def source: ConnectionSource = src
  protected def db: Database = database
  protected def backend: DdlBackend = DdlBackend.postgresql
  override def beforeAll(): Unit = { src = new JdbcSource(url); database = new Database(src) }
  override def afterAll(): Unit = src.close()

  test("F-W18-5: a key or a table a dropped table's foreign key stands on goes after that foreign key"):
    // a schema of its own, so that adoptLive sees only these tables
    sql("drop schema if exists ddl_release cascade"); sql("create schema ddl_release")
    val scoped = new JdbcSource(url + "&currentSchema=ddl_release")
    try
      val db2 = new Database(scoped)
      def run(text: String): Vector[String | Null] = { val c = scoped.lease(); try c.query(text, Nil) finally c.release(false) }
      val v1 = Reflection.of[NoteV1]
      val m  = new DdlManager(db2, backend)
      val approved = MigrationOptions(approvals = Set("drop:ddl_note_tr", "drop:ddl_note_tr_media"))
      // with a hook (the drops after it) and without (one sequence of statements)
      for hooks <- Seq(Seq(Hook("read-tr", "1", ctx => ctx.execute("select count(*) from ddl_note_tr"))), Nil) do
        run("drop table if exists ddl_note_tr_media"); run("drop table if exists ddl_note_tr"); run("drop table if exists ddl_note"); run(s"drop table if exists ${DdlManager.History}")
        assertEquals(m.migrate(v1).status, MigrationStatus.Created)
        run(s"drop table ${DdlManager.History}")
        // Hibernate's shape: a translation table whose key stands on its entity's (id, stamp), a key the model has not
        run("alter table ddl_note add constraint ddl_note_id_stamp_key unique (id, stamp)")
        run("create table ddl_note_tr (note_id uuid not null, stamp integer not null, title text, " +
          "constraint ddl_note_tr_fkey foreign key (note_id, stamp) references ddl_note (id, stamp))")
        // and a table that references it, dropped after it in the plan's order of names
        run("alter table ddl_note_tr add column id uuid primary key")
        run("create table ddl_note_tr_media (tr_id uuid not null constraint ddl_note_tr_media_fkey references ddl_note_tr (id))")
        m.adoptLive()
        val options = approved.copy(hooks = hooks)
        val text    = m.preview(options, v1).statements.mkString("\n")
        val release = text.indexOf("drop constraint \"ddl_note_tr_fkey\"")
        assert(release >= 0 && release < text.indexOf("drop constraint \"ddl_note_id_stamp_key\""), text)
        assert(text.indexOf("drop constraint \"ddl_note_tr_media_fkey\"") >= 0, text)
        assertEquals(m.migrate(options, v1).status, MigrationStatus.Migrated)
        assertEquals(run("select count(*)::text from information_schema.tables where table_schema = 'ddl_release' and table_name = 'ddl_note_tr'"), Vector("0"))
        assertEquals(m.migrate(v1).status, MigrationStatus.NoChange)
    finally
      scoped.close()
      sql("drop schema if exists ddl_release cascade")

/** On SQLite: a file of its own under `target/sqlite`; the rebuild of a table for `set not null`. */
class DdlSqliteSuite extends DdlCases:
  private var src: SqliteJdbcSource = null
  private var database: Database = null
  protected def source: ConnectionSource = src
  protected def db: Database = database
  protected def backend: DdlBackend = Sqlite.ddl
  override def beforeAll(): Unit =
    val dir = java.nio.file.Paths.get("target", "sqlite")
    java.nio.file.Files.createDirectories(dir)
    val file = dir.resolve("orm_ddl.db")
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    src = SqliteJdbcSource.file(file)
    database = new Database(src, dialect = Sqlite.dialect)
  override def afterAll(): Unit = src.close()
