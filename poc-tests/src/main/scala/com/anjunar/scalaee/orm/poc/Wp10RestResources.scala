package com.anjunar.scalaee.orm.poc

import java.io.OutputStream
import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.cdi.{ReadOnly, Transactional}
import com.anjunar.scalaee.orm.rs.ConsistentRead
import com.anjunar.scalaee.orm.json.OrmJson
import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.json.mapper.{JsonMapper, PreparedChange, View}
import com.anjunar.scalaee.json.mapper.spi.{AccessControl, JsonCodec}
import com.anjunar.scalaee.reflection.annotation.reflect
import com.anjunar.scalaee.rs.*
import com.anjunar.scalaee.rs.core.{Response, StreamingOutput}
import com.anjunar.scalaee.rs.ext.{ExceptionMapper, Provider}

// WP10 with scala-ee-orm-rs (docs/uow/design.md 5): resources whose session comes from the request's unit of work,
// for Wp10RestSuite.

/** What the resources saw, for the suite. */
object RestProbe:
  /** The last session a resource was given. */
  @volatile var seen: Session | Null = null

  /** Called while the body is written; the suite reads the database from another connection there. */
  @volatile var onWrite: () => String = () => ""

  /** What `onWrite` answered, with whether the session was in a transaction at that moment. */
  @volatile var atWrite: String = ""

  /** What CDI's `CurrentSession` answers, where the suite runs the request in a CDI request context (Wp10CurrentSuite). */
  @volatile var current: () => Session = () => throw new IllegalStateException("no CDI here")

@reflect @Path("wp10/notes")
class NotesResource:
  private def order(s: Session, id: String): Order = s.get[Order](UUID.fromString(id))

  private def describe(s: Session, id: String): String =
    RestProbe.seen = s
    s"read-only ${s.readOnly}; transaction ${s.inTransaction}; note ${order(s, id).note.get.getOrElse("-")}"

  private def change(s: Session, id: String, note: String): Order =
    RestProbe.seen = s
    val o = order(s, id)
    o.note.set(Some(note))
    s.save(o)
    o

  @GET @Path("{id}") def read(session: Session, @PathParam id: String): String = describe(session, id)

  /** CDI's `CurrentSession` against the unit's session (design 6.1). */
  @GET @Path("{id}/current") def current(session: Session, @PathParam id: String): String =
    s"same ${RestProbe.current() eq session}; ${describe(session, id)}"

  @POST @Path("{id}/current") def changeCurrent(session: Session, @PathParam id: String): String =
    val s = RestProbe.current()
    change(s, id, "current")
    s"same ${s eq session}; ${describe(session, id)}"

  @GET @Path("{id}/consistent") @ConsistentRead def consistent(session: Session, @PathParam id: String): String = describe(session, id)

  /** The stack's OAuth callback: a GET that writes. */
  @GET @Path("{id}/callback") @Transactional def callback(session: Session, @PathParam id: String): String =
    change(session, id, "callback")
    describe(session, id)

  /** A POST that only reads. */
  @POST @Path("{id}/peek") @ReadOnly def peek(session: Session, @PathParam id: String): String = describe(session, id)

  /** Saves, then writes a body of 100 KiB, past every buffer; the suite looks at the database while it is written. */
  @POST @Path("{id}") def write(session: Session, @PathParam id: String, @QueryParam note: String): StreamingOutput =
    change(session, id, note)
    new StreamingOutput:
      def write(out: OutputStream): Unit =
        RestProbe.atWrite = s"transaction ${session.inTransaction}; ${RestProbe.onWrite()}"
        val chunk = Array.fill[Byte](1024)('x'.toByte)
        for _ <- 1 to 100 do out.write(chunk)
        // a lazy load while the body is written still runs through the session
        out.write(s"|lines ${order(session, id).lines.size}".getBytes("UTF-8"))

  /** Saves and answers 409: rolled back. */
  @POST @Path("{id}/conflict") def conflict(session: Session, @PathParam id: String): Response =
    change(session, id, "conflict")
    Response.status(409).entity("conflict").build()

  /** Saves and throws, unmapped: a 500, rolled back. */
  @POST @Path("{id}/throws") def throws(session: Session, @PathParam id: String): String =
    change(session, id, "throws")
    throw new IllegalArgumentException("the method failed")

  /** Saves; the commit fails (a `beforeCommit` hook vetoes it). */
  @POST @Path("{id}/veto") def veto(session: Session, @PathParam id: String): String =
    change(session, id, "veto")
    session.beforeCommit(throw new IllegalStateException("vetoed at commit"))
    "saved" * 1000

  /** Saves; the commit fails with an exception that a mapper answers. */
  @POST @Path("{id}/refused") def refused(session: Session, @PathParam id: String): String =
    change(session, id, "refused")
    session.beforeCommit(throw new CommitRefused("a rule of the application"))
    "saved"

/** A failure of the commit that the application maps. */
final class CommitRefused(message: String) extends RuntimeException(message)

@reflect @Provider class CommitRefusedMapper extends ExceptionMapper[CommitRefused]:
  def toResponse(e: CommitRefused): Response = Response.status(409).entity(s"commit refused: ${e.getMessage}").build()

/** WP21 (F-OV1): a client's document changes an order's note through `OrmJson.prepare`; a stale version is a 409
  * through `StaleAggregateMapper`, a missing one under `?required=true` a 428.
  */
@reflect @Path("wp21/orders")
class VersionedOrders:
  @PUT @Path("{id}") def change(session: Session, @PathParam id: String, @QueryParam required: Option[String], body: String): String =
    val o      = session.get[Order](UUID.fromString(id))
    val check  = if required.contains("true") then OrmJson.VersionCheck.Required else OrmJson.VersionCheck.IfPresent
    val change = OrmJson.prepare(VersionedOrders.mapper, Json.parse(body), o, View[Order](_.note), check)
    if !change.ok then throw new IllegalArgumentException(change.problems.toString)
    change.apply()
    session.save(o)
    s"version ${o.version.get}; note ${o.note.get.getOrElse("-")}"

object VersionedOrders:
  private val instants = new JsonCodec[java.time.Instant]:
    def encode(value: java.time.Instant): Json                = Json.Str(value.toString)
    def decode(json: Json): Either[String, java.time.Instant] = Left("read-only")

  val mapper: JsonMapper = OrmJson.configure(JsonMapper.builder.access(AccessControl.permitAll)).codec[java.time.Instant](instants).build()

/** A-O14: a prepared change of an order, its target loaded through the request's unit (`OrmEntityLoader`) and its
  * version checked before the mapper plans (`OrmVersionCheck`); the method reads the state before the document
  * (`loadedValue`, `pendingChanges`) and saves.
  */
@reflect @Path("ao14/orders")
class ChangedOrders:
  @PUT @Path("{id}") @Consumes("application/json")
  def change(session: Session, @PathParam("id") change: PreparedChange[Order]): String =
    val o       = change.apply().target
    val prior   = session.loadedValue(o, "note")
    val pending = session.pendingChanges(o).flatMap(_.properties.map(p => s"${p.property} ${p.before.render} -> ${p.after.render}"))
    session.save(o)
    s"same ${session.find[Order](o.id.get).exists(_ eq o)}; prior $prior; pending ${pending.mkString(", ")}; version ${o.version.get}"

/** WP2 step 6: the locale the request's session works in. */
@reflect @Path("wp2/locale")
class SessionLocale:
  @GET def locale(session: Session): String = session.activeLocale
