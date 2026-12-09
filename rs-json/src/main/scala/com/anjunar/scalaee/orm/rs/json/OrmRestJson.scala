package com.anjunar.scalaee.orm.rs.json

import java.util.UUID

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.{Database, Root, Session, UnitOfWork}
import com.anjunar.scalaee.orm.cdi.CurrentSession
import com.anjunar.scalaee.orm.json.OrmJson
import com.anjunar.scalaee.orm.json.OrmJson.VersionCheck
import com.anjunar.scalaee.reflection.{ClassDescriptor, Reflection, Type}
import com.anjunar.scalaee.annotation.Priority
import com.anjunar.scalaee.cdi.inject.Inject
import com.anjunar.scalaee.json.mapper.JsonMappingException
import com.anjunar.scalaee.reflection.annotation.reflect
import com.anjunar.scalaee.rs.core.Response
import com.anjunar.scalaee.rs.ext.{BindingContext, ExceptionMapper, Provider}
import com.anjunar.scalaee.rs.json.{ProblemDetails, ProblemTypes}
import com.anjunar.scalaee.rs.json.mapper.{ChangeCheck, EntityLoader}

// The ORM behind JAX-RS's JSON module (1.1, A-O14; JAX-RS 12.4, 12.7): the request's roots loaded through its unit of
// work, and a client's version checked before the mapper plans. Register both with `JsonMapperFeature`:
//
//   JsonMapperFeature(mapper).loader(OrmEntityLoader.cdi(currentSession)).check(OrmVersionCheck())
//
// and `StaleAggregateMapper` (409) and `VersionRequiredMapper` (428) of `scala-ee-orm-rs` with the providers. `StaleProblemsMapper`
// answers the mapper's own refusal of a stale document (its problem `stale`) with 409 as well.

/** Loads a root by the id a path parameter or a document names, through the request's session (A-O14 point 1): `find`,
  * so an unknown id is `None` (JAX-RS answers 404), and a root the session holds already is that instance. `session`
  * answers the request's session: with CDI the request's unit's ([[OrmEntityLoader.cdi]]); JAX-RS's `EntityLoader` is
  * given no request, so a deployment without CDI passes its own way to the current request's session.
  */
final class OrmEntityLoader(session: () => Session) extends EntityLoader:
  def handles(tpe: Type): Boolean = OrmRestJson.rootOf(tpe).isDefined

  def load(tpe: Type, id: String): Option[Any] =
    val d = OrmRestJson.rootOf(tpe).getOrElse(throw new IllegalArgumentException(s"${tpe.show} is not a root"))
    scala.util.Try(UUID.fromString(id)).toOption.flatMap(u => session().findAll(d, Seq(u)).get(u))

  def id(entity: Any): String = entity match
    case r: Root => r.id.get.toString
    case other   => throw new IllegalArgumentException(s"not a root: $other")

object OrmEntityLoader:
  /** The request's unit of work's session through CDI's `CurrentSession` (design 6.1). */
  def cdi(current: CurrentSession): OrmEntityLoader = new OrmEntityLoader(() => current.get)

  /** Without CDI: the session of the unit of work this thread opened for `db` (`UnitOfWork.current`), as `OrmUnitOfWork`
    * or `OrmFilter` opened it for the request. JAX-RS converts a path parameter on the request's thread, before the
    * method; a request without a unit is an `IllegalStateException` (500).
    */
  def onThread(db: Database): OrmEntityLoader = new OrmEntityLoader(() =>
    UnitOfWork.current(db).getOrElse(throw new IllegalStateException(
      "no unit of work on this thread: register OrmUnitOfWork (or OrmFilter) so the request has one")).session)

/** WP21's version rule as JAX-RS's check before the mapper plans (A-O14 point 2): the document's version against the
  * loaded root's, a stale one `StaleAggregate` (409 through `StaleAggregateMapper`), a missing one under `Required`
  * `VersionRequired` (428). `check` is the application's rule, `IfPresent` by default; [[forRoot]] sets one root's.
  * Since `OrmJson.configure` registers the mapper's version hook, a mapper refuses a stale document as well (its
  * problem `stale`, a 400 of JAX-RS's); this check runs first and answers 409.
  */
final class OrmVersionCheck private (default: VersionCheck, byRoot: Vector[(ClassDescriptor[?], VersionCheck)]) extends ChangeCheck:
  def this(check: VersionCheck = VersionCheck.IfPresent) = this(check, Vector.empty)

  /** The rule for the roots of `T` and its subclasses. */
  def forRoot[T <: Root](check: VersionCheck)(using t: com.anjunar.scalaee.reflection.TypeToken[T]): OrmVersionCheck =
    new OrmVersionCheck(default, (Reflection.of[T] -> check) +: byRoot.filterNot(_._1 eq Reflection.of[T]))

  /** The rule for `root`: its class's, else the most specific base class's that has one, else the application's. */
  def ruleFor(root: Root): VersionCheck =
    Reflection.registry.forClass(root.getClass) match
      case Some(d) =>
        val matching = byRoot.filter((b, _) => (b eq d) || d.isSubclassOf(b))
        matching.find((b, _) => matching.forall((o, _) => (o eq b) || b.isSubclassOf(o))).orElse(matching.headOption).fold(default)(_._2)
      case None => default

  def check(target: Any, document: Json, context: BindingContext): Unit = target match
    case r: Root => OrmJson.checkVersion(document, r, ruleFor(r))
    case _       => ()

private[json] object OrmRestJson:
  private val root = Reflection.of[Root]

  def rootOf(tpe: Type): Option[ClassDescriptor[?]] =
    val d = tpe match
      case Type.Class(s)                  => Reflection.registry.bySymbol(s)
      case Type.Applied(Type.Class(s), _) => Reflection.registry.bySymbol(s)
      case _                              => None
    d.filter(_.isSubclassOf(root))

/** The mapper's refusal of a stale document as `409 Conflict` (1.1, A-O14 with the mapper's version hook): a
  * `JsonMappingException` with the problem `stale` (`OrmJson.configure` registers the hook, so a check `Off` or a
  * direct `mapper.prepare` reaches it); any other is JAX-RS's `400` with the problems, as `JsonMapperFeature` answers
  * it. Its priority (4900) puts it before the feature's own mapper for the same class. `validationFailed` and
  * `conflict` are the problem types; an application that set others with `JsonMapperFeature.problemTypes` registers an
  * instance with the same.
  *
  * Optional once JAX-RS answers the problem `stale` with 409 itself (its 1.1, after jax-rs f1df976); kept for an
  * application on a JAX-RS that does not.
  *
  * JAX-RS's CDI module makes every `@Provider` a bean: CDI builds it with the constructor without parameters, which
  * `@Inject` names (F-C4-12; the primary one takes two strings no bean has).
  */
@reflect @Provider @Priority(4900) final class StaleProblemsMapper(validationFailed: String, conflict: String) extends ExceptionMapper[JsonMappingException]:
  @Inject def this() = this(ProblemTypes.ValidationFailed, ProblemTypes.Conflict)

  def toResponse(e: JsonMappingException): Response =
    e.problems.all.find(_.code == "stale") match
      case Some(p) =>
        val sent = p.parameters.get("version").map(String.valueOf).getOrElse("?")
        val now  = p.parameters.get("current").map(String.valueOf).getOrElse("?")
        new ProblemDetails(409, conflict, "", Some(s"the document was read at version $sent, the aggregate is at $now"), None, Some(e.problems.toJson)).response
      case None => new ProblemDetails(400, validationFailed, "", Some(ProblemTypes.InvalidValues), None, Some(e.problems.toJson)).response
