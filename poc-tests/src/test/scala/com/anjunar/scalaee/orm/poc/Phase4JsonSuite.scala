package com.anjunar.scalaee.orm.poc

import java.time.Instant

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.json.mapper.{JsonMapper, View}
import com.anjunar.scalaee.json.mapper.spi.{AccessControl, JsonCodec, ReferenceRequest}
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.json.{OrmJson, ResolverPolicy, SessionResolver}
import com.anjunar.scalaee.reflection.Reflection

/** Phase 4 (docs/phase4/report.md): the JSON mapper adapter (4.3.1) against the laboratory. */
class Phase4JsonSuite extends LabSuite:

  private val instants = new JsonCodec[Instant]:
    def encode(value: Instant): Json                 = Json.Str(value.toString)
    def decode(json: Json): Either[String, Instant] = json match
      case Json.Str(s) => Right(Instant.parse(s))
      case _           => Left("an instant")

  private val mapper = OrmJson
    .configure(JsonMapper.builder.access(AccessControl.permitAll))
    .codec[Ref[Customer]](OrmJson.ref())
    .codec[Ref[Product]](OrmJson.ref())
    .codec[Instant](instants)
    .build()

  private val view = View[Order](_.note, _.lines.each.quantity)

  private def j(s: String): Json = Json.parse(s.replace('\'', '"'))

  test("write: what the view selects, references as ids"):
    val (ids, _) = fixture(1, 2)
    db.session:
      val s   = Session.current
      val o   = s.get[Order](ids.head)
      val out = mapper.write(o, view).render
      assert(out.contains(s"\"id\":\"${o.id.get}\""), out)
      assert(out.contains("\"quantity\":2"), out)
      val refs = mapper.write(o, View[Order](_.customer)).render
      assert(refs.contains(o.customer.get.id.get.toString), refs)

  test("merge: held children by id, a new child where permitted, a foreign child refused; resolver rounds counted"):
    val (ids, _) = fixture(2, 2)
    db.session:
      val s     = Session.current
      val o     = s.get[Order](ids(0))
      val other = s.get[Order](ids(1))
      val (a, b) = (o.lines(0).id.get, o.lines(1).id.get)
      val foreign = other.lines(0).id.get

      val strict = new SessionResolver(s)
      val doc    = j(s"{'note': 'merged', 'lines': [{'id': '$a', 'quantity': 9}, {'id': '$b', 'quantity': 2}, {'id': '$foreign', 'quantity': 1}]}")
      val refused = mapper.withResolver(strict).prepare(doc, o, view)
      assert(!refused.ok)
      assert(refused.problems.all.exists(_.code == "reference-refused"), refused.problems.all.map(_.code).toString)
      assertEquals(o.note.get, None, "nothing applied")

      val creating = new SessionResolver(s, new ResolverPolicy:
        override def mayCreate(r: ReferenceRequest): Boolean = r.owner.contains(o))
      val fresh = java.util.UUID.randomUUID()
      val ok    = mapper.withResolver(creating).prepare(j(s"{'note': 'merged', 'lines': [{'id': '$a', 'quantity': 9}, {'id': '$fresh', 'quantity': 4}]}"), o, view)
      assert(ok.ok, ok.problems.all.map(p => s"${p.path} ${p.code}").toString)
      assertEquals(creating.statements, 0, "children answer without a statement")
      assert(creating.rounds >= 1)
      ok.apply()
      assertEquals(o.lines.snapshot.map(_.quantity.get), Vector(9, 4))
      val changes = s.saveChanges(o)
      assert(changes.exists(c => c.kind == ChangeKind.Deleted && c.id == b), changes.mkString("\n"))
      assert(changes.exists(c => c.kind == ChangeKind.Inserted && c.id == fresh), changes.mkString("\n"))
    db.session:
      val s = Session.current
      assertEquals(s.get[Order](ids(0)).note.get, Some("merged"))

  test("references are read-only by default; the resolver finds roots in one statement per class and round"):
    val (ids, _) = fixture(2, 1)
    db.session:
      val s = Session.current
      val o = s.get[Order](ids(0))
      val c = s.get[Customer](o.customer.get.id.get)
      val doc = j(s"{'customer': '${c.id.get}'}")
      val p   = mapper.prepare(doc, o, View[Order](_.customer))
      assert(!p.ok, "a reference does not change through a document")
      val found = s.findAll(Reflection.of[Order], ids :+ java.util.UUID.randomUUID())
      assertEquals(found.keySet, ids.toSet)
      assert(found(ids(0)) eq o, "the instance the session holds")
