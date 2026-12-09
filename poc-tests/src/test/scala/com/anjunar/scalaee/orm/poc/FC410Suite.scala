package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.ddl.{DdlBackend, DdlManager, MigrationStatus, Model, Op}
import com.anjunar.scalaee.orm.schema.{SchemaDiff, SchemaManager}
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** F-C4-10: no derived foreign-key index where a key or index of the table already leads with its columns; the index
  * an earlier version derived goes in the next revision without an approval; on PostgreSQL and SQLite.
  */
class FC410Suite extends LabSuite:

  private val roots = Seq(Reflection.of[Fc410Video], Reflection.of[Fc410File], Reflection.of[Fc410Job],
    Reflection.of[Fc410Chunk], Reflection.of[Fc410Rendition], Reflection.of[Fc410Mark])
  private val tables = Seq("fc410_mark", "fc410_rendition", "fc410_chunk", "fc410_job", "fc410_file", "fc410_video")

  /** The indexes an earlier version derived, now redundant. */
  private val earlier = Vector(
    "fc410_job"       -> ("fc410_job_video_id_idx", "tenant, video_id"),
    "fc410_chunk"     -> ("fc410_chunk_file_id_idx", "tenant, file_id"),
    "fc410_rendition" -> ("fc410_rendition_video_id_idx", "tenant, video_id"),
    "fc410_rendition" -> ("fc410_rendition_file_id_idx", "tenant, file_id"))

  test("the schema: no foreign-key index a key or index leads with; another order keeps its own"):
    val s = db.schema(roots*)
    def indexes(t: String) = s.table(t).get.indexes.map(i => (i.name, i.columns)).sortBy(_._1)
    assertEquals(indexes("fc410_job"), Vector.empty, "the unique key is (tenant, video_id) exactly")
    assertEquals(indexes("fc410_chunk"), Vector.empty, "the unique key leads with (tenant, file_id)")
    assertEquals(indexes("fc410_rendition"), Vector(("fc410_rendition_file_at_idx", Vector("tenant", "file_id", "at"))),
      "both foreign keys covered: one by the unique key, one by the composite index")
    assertEquals(indexes("fc410_mark"), Vector(
      ("fc410_mark_file_id_idx", Vector("tenant", "file_id")),
      ("fc410_mark_video_at_idx", Vector("video_id", "at")),
      ("fc410_mark_video_id_idx", Vector("tenant", "video_id"))), "keys in another order do not cover")

  test("the schema module: an earlier version's redundant index is a safe drop, an operator's index is not"):
    val expected = db.schema(roots*)
    val actual = expected.copy(tables = expected.tables.map {
      case t if t.name == "fc410_job" =>
        t.copy(indexes = t.indexes :+ core.IndexDef("fc410_job_video_id_idx", Vector("tenant", "video_id")))
      case t if t.name == "fc410_mark" =>
        t.copy(indexes = t.indexes :+ core.IndexDef("operator_seq_idx", Vector("seq")))
      case t => t
    })
    assertEquals(SchemaDiff(expected, actual).map(c => (c.kind, c.subject, c.safe)), Vector(
      ("drop index", "fc410_job.fc410_job_video_id_idx", true),
      ("drop index", "fc410_mark.operator_seq_idx", false)))

  private def upgrade(on: Database, src: ConnectionSource, backend: DdlBackend, postgres: Boolean): Unit =
    def run(text: String) = { val c = src.lease(); try c.query(text, Nil) finally c.release(false) }
    def clean() = for t <- tables :+ DdlManager.History do run(on.dialect.dropTable(t))
    clean()
    try
      // a database an earlier version migrated: its model, recorded as revision 1, had the derived indexes, and so has
      // the database
      val m = new DdlManager(on, backend)
      assertEquals(m.migrate(roots*).status, MigrationStatus.Created)
      val target = on.schema(roots*)
      val before = target.copy(tables = target.tables.map(t =>
        t.copy(indexes = t.indexes ++ earlier.collect { case (tn, (n, cols)) if tn == t.name => core.IndexDef(n, cols.split(", ").toVector) })))
      for (t, (n, cols)) <- earlier do run(s"""create index "$n" on "$t" ($cols)""")
      run(s"update ${DdlManager.History} set model = '${Model.encode(before).replace("'", "''")}', fingerprint = '${Model.fingerprint(before)}' " +
        "where revision = 1")
      assertEquals(m.drift(), Vector.empty, "the database is as the earlier version left it")
      val plan = m.preview(roots*)
      assertEquals(plan.blockers, Vector.empty, plan.toString)
      assertEquals(plan.ops.collect { case Op.DropIndex(t, n) => (t, n) }.toSet, earlier.map((t, x) => (t, x._1)).toSet)
      assertEquals(plan.ops.size, earlier.size, "nothing else")
      assertEquals(plan.ops.flatMap(_.approval), Vector.empty, "no approval")
      val done = m.migrate(roots*)
      assertEquals((done.status, done.revision), (MigrationStatus.Migrated, 2))
      assertEquals(m.drift(), Vector.empty)
      assertEquals(m.migrate(roots*).status, MigrationStatus.NoChange)
      if postgres then assertEquals(SchemaManager.differences(on, roots*), Vector.empty)
      // the keys still serve: a row per tenant, the duplicate refused
      on.sessionIn(SessionScope(tenant = Some("ta"))):
        val s = Session.current
        val v = Fc410Video(); s.save(v)
        val j = Fc410Job(); j.video.set(Ref.of(v)); s.save(j)
        val k = Fc410Job(); k.video.set(Ref.of(v))
        assertEquals(intercept[UniqueViolation](s.save(k)).constraint, "fc410_job_video_key")
    finally clean()

  test("PostgreSQL: the upgrade drops the earlier redundant indexes in one revision, no approval, no drift"):
    upgrade(db, source, DdlBackend.postgresql, postgres = true)

  test("SQLite: the same upgrade"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_fc410.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try upgrade(new Database(lite, dialect = Sqlite.dialect), lite, Sqlite.ddl, postgres = false)
    finally lite.close()
