package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.ddl.{DdlBackend, DdlManager, HistoryBroken, MigrationOptions, MigrationRefused, MigrationStatus, Model, Planner}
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
    sql("alter table ddl_note drop column stamp"); sql("alter table ddl_note add column stamp text not null default ''")
    assertEquals(m.migrate(MigrationOptions(acceptManualMigration = Some(fp)), v4).status, MigrationStatus.ManuallyMigrated)
    sql(s"update ${DdlManager.History} set model = '[]' where revision = 2")
    intercept[HistoryBroken](m.preview(v4))
    sql(db.dialect.dropTable(DdlManager.History))
    assert(m.preview(v4).blockers.exists(_.contains("without a history")))
    assertEquals(m.migrate(MigrationOptions(adoptExisting = true), v4).status, MigrationStatus.Adopted)
    assertEquals(m.history().map(_._1), Vector(1))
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
