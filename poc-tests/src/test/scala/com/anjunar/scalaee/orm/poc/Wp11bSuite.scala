package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.ConstraintKind
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.property.ListProperty
import com.anjunar.scalaee.reflection.Reflection

/** WP11b (docs/wp11b/report.md): ordered lists of references, `ListProperty[Ref[T]]`, on PostgreSQL and SQLite. */
class Wp11bSuite extends LabSuite:

  private val roots = Seq(Reflection.of[W11Role], Reflection.of[W11bDraft])

  private def raw(src: ConnectionSource)(text: String): Vector[String | Null] =
    val c = src.lease()
    try c.query(text, Nil) finally c.release(false)

  test("the schema: a position column, keyed by owner and position, the stack's names"):
    val s = db.schema(roots*)
    val t = s.table("wp11b_related").get
    assertEquals(t.columns.map(c => (c.name, c.sqlType)), Vector(("draft_id", "uuid"), ("position", "integer"), ("related_id", "uuid")))
    assertEquals(t.constraints.find(_.kind == ConstraintKind.PrimaryKey).get.columns, Vector("draft_id", "position"))
    assertEquals(t.constraints.filter(_.kind == ConstraintKind.ForeignKey).map(c => (c.columns, c.references.get, c.cascade)),
      Vector((Vector("draft_id"), "wp11b_draft", true), (Vector("related_id"), "wp11b_draft", false)))
    assertEquals(s.table("wp11b_section_roles").get.columns.map(_.name), Vector("w11b_section_id", "idx", "roles_id"))

  private def lists(on: Database, src: ConnectionSource): Unit =
    val q = raw(src)
    on.recreateSchema(roots*)
    def draft(t: String): UUID = on.session { val d = W11bDraft(); d.title.set(t); Session.current.save(d); d.id.get }
    val Seq(a, b, c, d, e) = Seq("a", "b", "c", "d", "e").map(draft)
    val name = Map(a -> "a", b -> "b", c -> "c", d -> "d", e -> "e")
    def ref(id: UUID) = Ref[W11bDraft](id)
    val owner = draft("owner")
    // the rows as stored, in position order
    def stored(): String =
      q(s"select related_id::text from wp11b_related where draft_id = '$owner' order by position".replace("::text", if on.dialect eq Sqlite.dialect then "" else "::text"))
        .map(x => name(UUID.fromString(String.valueOf(x)))).mkString
    def positions(): String =
      q(s"select position from wp11b_related where draft_id = '$owner' order by position").map(String.valueOf).mkString(",")
    /** Changes the list in a session of its own, saves it, and answers what the save recorded and the stored order. */
    def change(f: ListProperty[Ref[W11bDraft]] => Unit): (Vector[String], String) =
      val recorded = on.session:
        val s = Session.current
        val x = s.get[W11bDraft](owner)
        f(x.related)
        val n0 = s.statementCount
        val ch = s.saveChanges(x).flatMap(_.properties.map(_.property))
        if ch.nonEmpty && !(on.dialect eq Sqlite.dialect) then assertEquals(s.statementCount - n0, 1, "one statement on PostgreSQL")
        ch
      on.session:
        val back = Session.current.get[W11bDraft](owner).related.snapshot.map(r => name(r.id.get)).mkString
        assertEquals(back, stored(), "read back in the stored order")
      (recorded, stored())
    assertEquals(change(l => Seq(a, b, c).foreach(i => l.add(ref(i)))), (Vector("related"), "abc"), "append")
    assertEquals(change(_.insert(1, ref(d))), (Vector("related"), "adbc"), "insert in the middle")
    assertEquals(change(_.removeAt(2)), (Vector("related"), "adc"), "remove in the middle")
    assertEquals(change(l => { val x = l(0); l.update(0, l(2)); l.update(2, x) }), (Vector("related"), "cda"), "a swap")
    assertEquals(change(_.move(0, 2)), (Vector("related"), "dac"), "a rotation (a move)")
    assertEquals(change(l => l.setAll(l.snapshot.reverse)), (Vector("related"), "cad"), "a reversal")
    assertEquals(change(l => { l.add(ref(a)); l.add(ref(a)) }), (Vector("related"), "cadaa"), "duplicates")
    assertEquals(positions(), "0,1,2,3,4")
    assertEquals(change(l => l.setAll(Vector(ref(e)))), (Vector("related"), "e"), "cut to one")
    assertEquals(change(_ => ()), (Vector.empty, "e"), "unchanged: nothing recorded, nothing sent")
    assertEquals(change(_.clear()), (Vector("related"), ""), "emptied")
    // the version moves with a change of the list alone; the record holds the ids in order
    on.session:
      val s = Session.current
      val x = s.get[W11bDraft](owner)
      val v = x.version.get
      x.related.addAll(Seq(ref(b), ref(a)))
      val pc = s.saveChanges(x).head.properties.head
      assertEquals(pc.after, Json.Arr(Vector(b, a).map(i => Json.Str(i.toString))))
      assertEquals(x.version.get, v + 1)
    // an owned entity's list, its own position column; insert and change in one save
    val sid = on.session:
      val s = Session.current
      val x = s.get[W11bDraft](owner)
      val role = W11Role(); role.name.set("r"); s.save(role)
      val sec = W11bSection(); sec.label.set("s"); sec.roles.addAll(Seq(Ref[W11Role](role.id.get), Ref[W11Role](role.id.get)))
      x.sections.add(sec)
      x.related.update(0, ref(c))
      s.save(x)
      sec.id.get
    assertEquals(q(s"select idx from wp11b_section_roles where w11b_section_id = '$sid' order by idx").map(String.valueOf).mkString(","), "0,1")
    // queries over a list; a target in the list cannot be deleted
    on.session:
      val s = Session.current
      assertEquals(s.query[W11bDraft].where(_.related.includesId(c)).list.map(_.title.get), Vector("owner"))
      // F-C4-13
      assertEquals(s.query[W11bDraft].where(_.related.includesAnyId(Seq(UUID.randomUUID(), c))).list.map(_.title.get), Vector("owner"))
      assertEquals(s.query[W11bDraft].where(_.related.includesAnyId(Vector.empty)).count, 0L)
      assertEquals(s.query[W11bDraft].where(_.related.includesAllIds(Seq(c))).list.map(_.title.get), Vector("owner"))
      assertEquals(s.query[W11bDraft].where(_.related.includesAllIds(Seq(c, UUID.randomUUID()))).count, 0L)
      assertEquals(s.query[W11bDraft].where(_.related.includesAllIds(Nil)).count, 6L)
      assertEquals(s.query[W11bDraft].where(_.related.hasAny).count, 1L)
      assertEquals(s.query[W11bDraft].where(x => exists(x.related.each.get.title === "a")).count, 1L)
      assertEquals(s.query[W11bDraft].where(_.related.hasNone).count, 5L)
    on.session(intercept[StillReferenced](Session.current.delete(Session.current.get[W11bDraft](c))))
    // loaded in chunks: one statement for the owners of the session
    on.session:
      val s   = Session.current
      val all = s.query[W11bDraft].orderBy(_.title.asc).list
      val n0  = s.statementCount
      all.last.related.snapshot
      assertEquals(s.statementCount - n0, 1)
      assert(all.take(3).forall(_.related.isLoaded))

  test("PostgreSQL: an ordered list of references through appends, inserts, removals, swaps, rotations, reversals, duplicates"):
    lists(db, source)

  test("SQLite: the same lists"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp11b.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try lists(new Database(lite, dialect = Sqlite.dialect), lite)
    finally lite.close()

  test("the DDL manager creates the link tables and finds no drift on both databases"):
    import com.anjunar.scalaee.orm.ddl.{DdlBackend, DdlManager, MigrationStatus}
    def check(on: Database, src: ConnectionSource, backend: DdlBackend): Unit =
      def run(text: String) = { val c = src.lease(); try c.query(text, Nil) finally c.release(false) }
      def clean() =
        for t <- Seq("wp11b_related", "wp11b_section_roles", "wp11b_section", "wp11b_draft", "wp11_role", DdlManager.History) do
          run(on.dialect.dropTable(t))
      clean()
      try
        val m = new DdlManager(on, backend)
        assertEquals(m.migrate(roots*).status, MigrationStatus.Created)
        assertEquals(m.drift(), Vector.empty)
        assertEquals(m.migrate(roots*).status, MigrationStatus.NoChange)
      finally clean()
    check(db, source, DdlBackend.postgresql)
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp11b_ddl.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try check(new Database(lite, dialect = Sqlite.dialect), lite, Sqlite.ddl)
    finally lite.close()