package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.json.mapper.{BindingMode, JsonMapper}
import com.anjunar.scalaee.json.mapper.spi.{AccessControl, EntityResolver, JsonCodec, ReferenceRequest, Resolution}
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.json.OrmJson

/** F-C4-5: `Entity.id` and `Root.version` are bound by `OrmJson.configure` and `configureClient` under every binding
  * mode; an application's own binding of them stands, before or after, without an error.
  */
class OrmJsonBindingSuite extends munit.FunSuite:

  private val instants = new JsonCodec[java.time.Instant]:
    def encode(value: java.time.Instant): Json                = Json.Str(value.toString)
    def decode(json: Json): Either[String, java.time.Instant] = json match
      case Json.Str(s) => Right(java.time.Instant.parse(s))
      case _           => Left("an instant")

  private def base(mode: BindingMode) = JsonMapper.builder.access(AccessControl.permitAll).binding(mode).codec[java.time.Instant](instants)

  private val order =
    val o = new Order
    o.version.set(7L)
    o

  private def keys(j: Json): Set[String] = j match
    case Json.Obj(fields) => fields.map(_._1).toSet
    case other            => fail(s"not an object: ${other.render}")

  for mode <- Seq(BindingMode.Annotated, BindingMode.All) do
    test(s"$mode: the server's mapper writes id and version"):
      val k = keys(OrmJson.configure(base(mode)).build().write(order))
      assert(k("id") && k("version"), k.toString)

    test(s"$mode: the client's mapper reads id, version and a reference by its id"):
      // the client's store: every reference names a customer it holds
      val store = new EntityResolver:
        def resolve(requests: Seq[ReferenceRequest]): Seq[Resolution] = requests.map { r =>
          val c = new Customer
          c.id.set(UUID.fromString(String.valueOf(r.id)))
          Resolution.Existing(c)
        }
      val client = OrmJson.configureClient(base(mode).bind[Order](_.name(_.customer, "customer")).resolver(store)).build()
      val (id, cust) = (UUID.randomUUID(), UUID.randomUUID())
      val read = client.read[Order](Json.parse(s"""{"id":"$id","version":7,"customer":{"id":"$cust"}}"""))
      assertEquals((read.id.get, read.version.get, read.customer.get.id), (id, 7L, Some(cust)))
      val sent = client.write(read)
      assert(keys(sent)("version"), "the client sends the version back")
      assert(sent.render.contains(cust.toString), sent.render)

  test("the stack's explicit binds still work, before configure and after"):
    val before = OrmJson.configure(base(BindingMode.Annotated).bind[Entity](_.name(_.id, "id")).bind[Root](_.name(_.version, "version"))).build()
    val after  = OrmJson.configure(base(BindingMode.Annotated)).bind[Entity](_.name(_.id, "id")).bind[Root](_.name(_.version, "version")).build()
    for m <- Seq(before, after) do
      val k = keys(m.write(order))
      assert(k("id") && k("version"), k.toString)

  test("an application's own name wins, before configure and after"):
    val before = OrmJson.configureClient(base(BindingMode.Annotated).bind[Entity](_.name(_.id, "uuid")).bind[Root](_.name(_.version, "rev"))).build()
    val after  = OrmJson.configureClient(base(BindingMode.Annotated)).bind[Entity](_.name(_.id, "uuid")).bind[Root](_.name(_.version, "rev")).build()
    for m <- Seq(before, after) do
      val k = keys(m.write(order))
      assert(k("uuid") && k("rev") && !k("id") && !k("version"), k.toString)

  test("the mapper binds them itself too (json-mapper 5aece55): without the ORM's binds, and both together, one JSON"):
    val mapperOnly = base(BindingMode.Annotated).identity[Entity](_.id).version[Root](_.version).build()
    val k = keys(mapperOnly.write(order))
    assert(k("id") && k("version"), k.toString)
    // the ORM's binds on top of the mapper's: the same document, no duplicate-binding problem, server and client
    val server = OrmJson.configure(base(BindingMode.Annotated)).build().write(order).render
    val client = OrmJson.configureClient(base(BindingMode.Annotated)).build().write(order).render
    val plain  = base(BindingMode.Annotated).identity[Entity](_.id).version[Root](_.version).build().write(order).render
    assertEquals(server, plain)
    assertEquals(client, plain)
    assertEquals(plain, s"""{"id":"${order.id.get}","version":7}""")
