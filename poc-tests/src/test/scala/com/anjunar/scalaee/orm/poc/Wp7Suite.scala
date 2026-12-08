package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.json.mapper.{InputRules, JsonMapper, MergeOptions, PreparedChange, View}
import com.anjunar.scalaee.json.mapper.spi.{AccessControl, JsonCodec, ReferenceRequest}
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.json.{OrmJson, ResolverPolicy, SessionResolver}
import com.anjunar.scalaee.property.path.each
import com.anjunar.scalaee.reflection.Reflection

/** WP7 (XR-O4, XR-O6; the mapper's 1.1, A-J1): the mapper's reference and owner-pointer cases against the ORM's own
  * `Ref`, `@Owner` and `SessionResolver`, on the laboratory. The documents follow the mapper's scenarios `references`
  * and `owner-pointers` (`mapper-tests/…/ReferenceScenarios.scala`), with the ORM's types in place of the stand-ins.
  */
class Wp7Suite extends LabSuite:

  override def beforeAll(): Unit =
    super.beforeAll()
    db.recreateSchema(Reflection.of[Album])

  private val instants = new JsonCodec[java.time.Instant]:
    def encode(value: java.time.Instant): Json = Json.Str(value.toString)
    def decode(json: Json): Either[String, java.time.Instant] = Left("read-only")

  private def base: JsonMapper.Builder = OrmJson.configure(JsonMapper.builder.access(AccessControl.permitAll)).codec[java.time.Instant](instants)

  private def mapper(resolver: SessionResolver | Null = null, rules: InputRules = InputRules.lenient): JsonMapper =
    val b = base.inputRules(rules)
    (if resolver == null then b else b.resolver(resolver)).build()

  private def j(s: String): Json = Json.parse(s.replace('\'', '"'))

  private def codes(c: PreparedChange[?]): Seq[String] = c.problems.all.map(p => s"${p.pathText} ${p.code}")

  private val orderView = View[Order](_.note, _.customer)

  test("write: a reference as {id} or null, never loaded; a view through a loaded one expands it; a codec keeps 1.0's string"):
    val (ids, _) = fixture(1, 1)
    db.session:
      val s = Session.current
      val o = s.get[Order](ids.head)
      val c = o.customer.get.id.get
      assertEquals(mapper().write(o, orderView).render, s"""{"id":"${o.id.get}","customer":{"id":"$c"},"note":null}""")
      assert(!o.customer.get.isLoaded, "writing loaded nothing")
      val expanding = View[Order](_.customer.get.get.name)
      assertEquals(mapper().write(o, expanding).render, s"""{"id":"${o.id.get}","customer":{"id":"$c"}}""", "not loaded: its identity")
      o.customer.set(Ref.of(s.get[Customer](c)))
      assert(mapper().write(o, expanding).render.contains(s"""{"id":"$c","name":"""), "loaded: the target through the view")
      val coded = base.codec[Ref[Customer]](OrmJson.ref()).build()
      assertEquals(coded.write(o, orderView).render, s"""{"id":"${o.id.get}","customer":"$c","note":null}""", "D-W1: 1.0's form where the codec is registered")

  private def customer(name: String)(using s: Session): UUID =
    val c = Customer()
    c.name.set(name)
    s.save(c)
    c.id.get

  test("merge: the written document asks nothing; another reference in one statement, saved; unknown and refused ones fail"):
    val (ids, _) = fixture(1, 1)
    val (other, third) = db.session((customer("Other"), customer("Third")))  // stored by another session, so the resolver reads them
    db.session:
      val s        = Session.current
      val o        = s.get[Order](ids(0))
      val resolver = new SessionResolver(s)
      val m        = mapper(resolver)
      val back     = m.prepare(m.write(o, orderView), o, orderView)
      assert(back.ok && back.changes.isEmpty, back.toString)
      assertEquals(resolver.rounds, 0, "an unchanged reference asks the resolver nothing")
      val moved = m.prepare(j(s"{'customer': {'id': '$other'}}"), o, orderView)
      assert(moved.ok, codes(moved).toString)
      assertEquals((resolver.rounds, resolver.statements), (1, 1))
      moved.apply()
      assertEquals(o.customer.get.id, Some(other))
      assert(o.customer.get.isLoaded, "the resolver's root, as a loaded reference")
      s.save(o)
      assertEquals(sql("select customer_id::text from orders where id = $1::uuid", ids(0).toString).head, other.toString)
      val unknown = m.prepare(j(s"{'customer': {'id': '${UUID.randomUUID()}'}}"), o, orderView)
      assertEquals(codes(unknown), Seq("/customer reference-refused"))
      val refusing = mapper(new SessionResolver(s, new ResolverPolicy:
        override def mayUse(root: Root, r: ReferenceRequest): Boolean = !root.isInstanceOf[Customer]))
      assertEquals(codes(refusing.prepare(j(s"{'customer': {'id': '$third'}}"), o, orderView)), Seq("/customer reference-refused"))
      assertEquals(codes(refusing.prepare(j(s"{'customer': {'id': '$other'}}"), o, orderView)), Nil, "the same identity asks nothing")

  test("input: keys beside the identity are not accepted; strict refuses them; a bare string id reads as {id}"):
    val (ids, _) = fixture(1, 1)
    db.session:
      val s     = Session.current
      val o     = s.get[Order](ids(0))
      val other = customer("Other")
      val doc   = j(s"{'customer': {'id': '$other', 'name': 'renamed'}}")
      val lenient = mapper(new SessionResolver(s)).prepare(doc, o, orderView)
      assert(lenient.ok && lenient.notes.exists(_.code == "not-accepted"), lenient.notes.toString)
      val strict = mapper(new SessionResolver(s), InputRules.strict).prepare(doc, o, orderView)
      assertEquals(codes(strict), Seq("/customer/name not-accepted"))
      // F-W7-1, fixed in the mapper's 1.1: without the codec a bare identity at a reference position is {"id": …}
      val bare     = mapper(new SessionResolver(s))
      val text     = bare.prepare(j(s"{'customer': '$other'}"), o, orderView)
      assert(text.ok, codes(text).toString)
      text.apply()
      assertEquals(o.customer.get.id, Some(other))
      val third    = customer("Third")
      val patched  = bare.prepare(bare.patch[Order](j(s"{'customer': '$third'}"), orderView), o)
      assert(patched.ok, codes(patched).toString)
      patched.apply()
      assertEquals(o.customer.get.id, Some(third), "a patch with a bare id")
      assertEquals(codes(bare.prepare(j("{'customer': ''}"), o, orderView)), Seq("/customer reference-not-found"))
      val accepting = OrmJson.ref[Customer](_ => true)
      assertEquals(accepting.decode(j(s"{'id': '$other'}")), Right(Ref[Customer](other)), "the codec reads {id} too (D-W1)")
      assertEquals(accepting.decode(Json.Str(other.toString)), Right(Ref[Customer](other)))

  test("a new order names its customer: the reference in the resolver's round, saved as a foreign key"):
    val (ids, _) = fixture(1, 1)
    db.session:
      val s        = Session.current
      val c        = s.get[Order](ids.head).customer.get.id.get
      val resolver = new SessionResolver(s)
      val created  = mapper(resolver).prepareNew[Order](j(s"{'note': 'new', 'customer': {'id': '$c'}}"), orderView, MergeOptions())
      assert(created.ok, codes(created).toString)
      val o = created.apply().target
      assertEquals(o.customer.get.id, Some(c))
      s.save(o)
      assertEquals(sql("select customer_id::text from orders where id = $1::uuid", o.id.get.toString).head, c.toString)

  test("tracking and the stale check compare references by identity: loaded or not is no change"):
    val (ids, _) = fixture(1, 1)
    db.session:
      val s       = Session.current
      val o       = s.get[Order](ids.head)
      val tracked = mapper().track(o, orderView)
      o.customer.set(Ref.of(o.customer.get.get))
      assert(!tracked.isChanged, tracked.changes.render)

  private def album(): Album =
    val a = Album()
    a.title.set("Blue")
    Seq("one", "two").foreach { n => val t = Track(); t.name.set(n); a.tracks.add(t) }
    a

  test("owner pointers (@Owner): never written by View.all, the owner's identity where a view names it, never read"):
    db.session:
      val s = Session.current
      val a = album()
      s.save(a)
      val t0  = a.tracks(0)
      val all = mapper().write(a).render
      assert(!all.contains("\"album\""), all)
      val named = View[Album](_.title, _.tracks.each.name, _.tracks.each.album)
      assert(mapper().write(a, named).render.contains(s""""album":{"id":"${a.id.get}"}"""), mapper().write(a, named).render)
      val other   = UUID.randomUUID()
      val doc     = j(s"{'tracks': [{'id': '${t0.id.get}', 'album': {'id': '$other'}}, {'id': '${a.tracks(1).id.get}'}]}")
      val lenient = mapper(new SessionResolver(s)).prepare(doc, a, named)
      assert(lenient.ok, codes(lenient).toString)
      lenient.apply()
      assert(t0.album.get.exists(_ eq a), "the owner pointer was not read")
      val strict = mapper(new SessionResolver(s), InputRules.strict).prepare(doc, a, named)
      assert(codes(strict).exists(_.endsWith("read-only")), codes(strict).toString)
      val back = mapper(new SessionResolver(s)).prepare(mapper().write(a, named), a, named)
      assert(back.ok && back.changes.isEmpty, "sent back, it asks nothing")

  test("owner pointers: a new track from a document gets its owner from Property's hook when it is added"):
    db.session:
      val s = Session.current
      val a = album()
      s.save(a)
      val resolver = new SessionResolver(s, new ResolverPolicy:
        override def mayCreate(r: ReferenceRequest): Boolean = r.owner.contains(a))
      val fresh  = UUID.randomUUID()
      val view   = View[Album](_.tracks.each.name)
      val change = mapper(resolver).prepare(j(s"{'tracks': [{'id': '${a.tracks(0).id.get}'}, {'id': '${a.tracks(1).id.get}'}, {'id': '$fresh', 'name': 'three'}]}"), a, view)
      assert(change.ok, codes(change).toString)
      change.apply()
      val added = a.tracks(2)
      assertEquals(added.name.get, "three")
      assert(added.album.get.exists(_ eq a), "set by the containment hook (XR-O5), not by the mapper")
      s.save(a)
    db.session:
      val s = Session.current
      assertEquals(sql("select count(*)::text from track where name = 'three'").head, "1")
