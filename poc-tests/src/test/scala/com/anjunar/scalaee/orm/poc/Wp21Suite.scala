package com.anjunar.scalaee.orm.poc

import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.json.mapper.{JsonMapper, View}
import com.anjunar.scalaee.json.mapper.spi.{AccessControl, JsonCodec}
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.json.OrmJson
import com.anjunar.scalaee.orm.json.OrmJson.VersionCheck
import com.anjunar.scalaee.orm.rs.{OrmSessionBinder, OrmUnitOfWork, StaleAggregateMapper, VersionRequiredMapper}
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.rs.runtime.RestApplication
import com.anjunar.scalaee.rs.runtime.memory.{InMemoryFloor, MemoryRequest}

/** WP21 (F-OV1, the mapper's remark of 2026-12-08): a version is not a lock by itself. The mapper treats `version` as
  * read-only and under lenient rules only notes it; the save checks the root's version in memory, which is the current
  * one when the root was loaded in the same request. So a client that read an older version would overwrite another
  * writer's change. `OrmJson.prepare` compares the document's version with the loaded root's first.
  */
class Wp21Suite extends LabSuite:

  private val mapper = VersionedOrders.mapper
  private val view   = View[Order](_.note)

  /** The mapper as 1.0 configured it, without the version hook (`OrmJson.configure(builder, versions = false)`). */
  private val legacy = OrmJson.configure(JsonMapper.builder.access(AccessControl.permitAll), versions = false)
    .codec[java.time.Instant](new JsonCodec[java.time.Instant]:
      def encode(value: java.time.Instant): Json                = Json.Str(value.toString)
      def decode(json: Json): Either[String, java.time.Instant] = Left("read-only")
    ).build()


  private def doc(version: Option[Long], note: String): Json =
    Json.parse(version.fold(s"""{"note":"$note"}""")(v => s"""{"version":$v,"note":"$note"}"""))

  /** A client reads the order at `read`; another writer saves it after; the order is then at `read + 1`. */
  private def readThenChangedElsewhere(on: Database, id: UUID): Long =
    val read = on.session(Session.current.get[Order](id).version.get)
    on.session:
      val s = Session.current
      val o = s.get[Order](id)
      o.note.set(Some(s"other writer at $read"))
      s.save(o)
    read

  private def scenario(on: Database, id: UUID): Unit =
    val stale = readThenChangedElsewhere(on, id)
    // 1.0's path, the mapper alone without its version hook: the stale document goes through and overwrites the other
    // writer's note (the gap)
    on.session:
      val s = Session.current
      val o = s.get[Order](id)
      val c = legacy.prepare(doc(Some(stale), "stale, mapper only"), o, view)
      assert(c.ok, c.problems.toString)
      c.apply()
      s.save(o)
    on.session(assertEquals(Session.current.get[Order](id).note.get, Some("stale, mapper only"), "the gap: nothing refused it"))
    // the mapper with the hook (OrmJson.configure): a direct prepare refuses it as `stale`, under lenient rules too
    val read = readThenChangedElsewhere(on, id)
    on.session:
      val s = Session.current
      val o = s.get[Order](id)
      val c = mapper.prepare(doc(Some(read), "stale, hooked"), o, view)
      assertEquals(c.problems.all.map(_.code), Vector("stale"))
      intercept[StaleAggregate](OrmJson.refuseStale(c, o))
      assertEquals(o.note.get, Some(s"other writer at $read"))
      assert(mapper.prepare(doc(Some(o.version.get), "x"), o, view).ok, "the current version asks nothing")
    // the ORM's path: refused before anything is planned or written
    val again = readThenChangedElsewhere(on, id)
    on.session:
      val s = Session.current
      val o = s.get[Order](id)
      val e = intercept[StaleAggregate](OrmJson.prepare(mapper, doc(Some(again), "stale"), o, view))
      assertEquals(e.expected, again)
      assert(e.getMessage.contains(s"the aggregate is at ${again + 1}"), e.getMessage)
      assertEquals(o.note.get, Some(s"other writer at $again"), "nothing applied")
      intercept[StaleAggregate](OrmJson.prepare(mapper, mapper.patch[Order](doc(Some(again), "stale patch"), view), o, VersionCheck.IfPresent))
      // the current version passes, and the save commits
      val ok = OrmJson.prepare(mapper, doc(Some(o.version.get), "current"), o, view)
      assert(ok.ok, ok.problems.toString)
      ok.apply()
      s.save(o)
    on.session(assertEquals(Session.current.get[Order](id).note.get, Some("current")))
    // no version: IfPresent keeps 1.0's behaviour; Required refuses; a version that is no number is refused; Off is 1.0
    on.session:
      val s = Session.current
      val o = s.get[Order](id)
      assert(OrmJson.prepare(mapper, doc(None, "no version"), o, view).ok)
      intercept[VersionRequired](OrmJson.prepare(mapper, doc(None, "no version"), o, view, VersionCheck.Required))
      intercept[VersionRequired](OrmJson.prepare(mapper, Json.parse("""{"version":"x","note":"n"}"""), o, view))
      assert(OrmJson.prepare(mapper, Json.parse(s"""{"version":"${o.version.get}","note":"n"}"""), o, view).ok, "a long as a string")
      assert(OrmJson.prepare(legacy, doc(Some(0), "off"), o, view, VersionCheck.Off).ok, "Off with the 1.0 mapper: 1.0's behaviour")
      assertEquals(OrmJson.prepare(mapper, doc(Some(0), "off"), o, view, VersionCheck.Off).problems.all.map(_.code), Vector("stale"), "the hook still refuses")
      val fresh = Order()
      OrmJson.checkVersion(doc(Some(7), "new"), fresh, VersionCheck.Required) // a new root is not checked

  test("PostgreSQL: a stale document is StaleAggregate before anything is written; the current one saves"):
    val (ids, _) = fixture(1, 1)
    scenario(db, ids.head)

  test("SQLite: the same"):
    val dir = java.nio.file.Paths.get("target", "sqlite")
    java.nio.file.Files.createDirectories(dir)
    val file = dir.resolve("orm_wp21.db")
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try
      val sdb = new Database(lite, dialect = Sqlite.dialect)
      sdb.recreateSchema(Reflection.of[Manufacturer], Reflection.of[Product], Reflection.of[Customer], Reflection.of[Order])
      val id = sdb.session:
        val s = Session.current
        val c = Customer(); c.name.set("Ada"); s.save(c)
        val o = Order(); o.customer.set(Ref.of(c)); s.save(o)
        o.id.get
      scenario(sdb, id)
    finally lite.close()

  test("REST: a stale document is 409 (StaleAggregateMapper), a missing required version 428, the current one 200"):
    val (ids, _) = fixture(1, 1)
    val id       = ids.head
    val app = RestApplication.builder
      .resources(Reflection.of[VersionedOrders])
      .providers(Reflection.of[StaleAggregateMapper], Reflection.of[VersionRequiredMapper])
      .register(OrmUnitOfWork(db, _ => SessionScope()))
      .register(new OrmSessionBinder)
      .build()
    val f     = new InMemoryFloor(app)
    val stale = readThenChangedElsewhere(db, id)
    def put(query: String, body: String) =
      val r = f.call(MemoryRequest.withBody("PUT", s"/wp21/orders/$id$query", body, "content-type" -> "text/plain"))
      (r.status, new String(r.body, UTF_8))
    val (s1, b1) = put("", s"""{"version":$stale,"note":"stale"}""")
    assertEquals(s1, 409, b1)
    assert(b1.contains("is not at version"), b1)
    assertEquals(put("?required=true", """{"note":"none"}""")._1, 428)
    assertEquals(put("", s"""{"version":${stale + 1},"note":"rest"}"""), (200, s"version ${stale + 2}; note rest"))
    assertEquals(version("orders", id), stale + 2)

  test("a client's mapper (OrmJson.configureClient) takes the server's version from its answer; the server's does not"):
    val client = OrmJson.configureClient(JsonMapper.builder.access(AccessControl.permitAll))
      .codec[java.time.Instant](new JsonCodec[java.time.Instant]:
        def encode(value: java.time.Instant): Json                = Json.Str(value.toString)
        def decode(json: Json): Either[String, java.time.Instant] = json match { case Json.Str(s) => Right(java.time.Instant.parse(s)); case _ => Left("an instant") }
      ).build()
    val (ids, _) = fixture(1, 1)
    val v      = db.session(Session.current.get[Order](ids.head).version.get)
    val answer = Json.parse(s"""{"id":"${ids.head}","version":$v,"note":"from the server"}""") // as the server answers it
    assertEquals(client.read[Order](answer).version.get, v, "the client takes the version")
    assertEquals(mapper.read[Order](answer).version.get, -1L, "the server's mapper never takes one from a document")
