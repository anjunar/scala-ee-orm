package com.anjunar.scalaee.orm.json

import java.util.UUID

import scala.collection.mutable

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.json.mapper.{JsonMapper, MergeOptions, Patch, PreparedChange, View}
import com.anjunar.scalaee.json.mapper.spi.{EntityResolver, JsonCodec, ReferenceAdapter, ReferenceRequest, Resolution}
import com.anjunar.scalaee.orm.{Entity, Owner, Ref, Root, Session, StaleAggregate, VersionRequired}
import com.anjunar.scalaee.reflection.{ClassDescriptor, Reflection, TypeToken}

// The session side of JSON Mapper XR-J4 (docs/ARCHITECTURE.md 4.3.1): identities, a resolver over the session, and
// references as ids. The mapper stays independent of the ORM; this module depends on both.

/** What the caller may do with the objects a document names (4.3.1, step 1): the application's authorisation within
  * its tenant. The defaults allow every existing root the session finds and refuse every creation.
  */
trait ResolverPolicy:
  /** Whether the document may use this existing root at this position. */
  def mayUse(root: Root, request: ReferenceRequest): Boolean = true

  /** Whether the document may create an object at this position: an owned child its owner does not hold yet, or a
    * root no one has stored.
    */
  def mayCreate(request: ReferenceRequest): Boolean = false

object ResolverPolicy:
  val default: ResolverPolicy = new ResolverPolicy {}

/** The ORM's `EntityResolver` (4.3.1, step 2): bound to one caller and one session; one statement per root class and
  * round for what the session does not hold, request order kept, one answer per position. An owned child the target
  * holds is used; a child the owner does not hold is created where the policy permits it and refused otherwise, so
  * that a document cannot move another aggregate's child. A root comes from the session, authorised by the policy.
  * On Node.js a round's statement suspends under JSPI between rounds, never in the mapper's phase 2 (10.1, XR-O1).
  */
final class SessionResolver(session: Session, policy: ResolverPolicy = ResolverPolicy.default) extends EntityResolver:
  private var roundCount     = 0
  private var statementCount = 0

  /** The rounds answered and the statements they sent, counted apart from loading and saving the root (4.3.1). */
  def rounds: Int     = roundCount
  def statements: Int = statementCount

  def resolve(requests: Seq[ReferenceRequest]): Seq[Resolution] =
    roundCount += 1
    val roots = mutable.LinkedHashMap.empty[String, (ClassDescriptor[?], mutable.LinkedHashSet[UUID])]
    for r <- requests if r.held.isEmpty && OrmJson.isRoot(r.actual) do
      OrmJson.uuid(r.id).foreach(id => roots.getOrElseUpdate(r.actual.id.value, (r.actual, mutable.LinkedHashSet.empty))._2 += id)
    val found = roots.values.map { (d, ids) =>
      val before = session.statementCount
      val byId   = session.findAll(d, ids.toSeq)
      statementCount += session.statementCount - before
      d.id.value -> byId
    }.toMap
    requests.map { r =>
      r.held match
        case Some(root: Root) => if policy.mayUse(root, r) then Resolution.Existing(root) else Resolution.Refused("not permitted")
        case Some(held)       => Resolution.Existing(held)
        case None if OrmJson.isRoot(r.actual) =>
          OrmJson.uuid(r.id).flatMap(id => found.get(r.actual.id.value).flatMap(_.get(id))) match
            case Some(root) if policy.mayUse(root, r) => Resolution.Existing(root)
            case Some(_)                              => Resolution.Refused("not permitted")
            case None if policy.mayCreate(r)          => Resolution.New
            case None                                 => Resolution.Refused("unknown")
        case None => if policy.mayCreate(r) then Resolution.New else Resolution.Refused("not a child of its owner")
    }

object OrmJson:
  private val rootDescriptor = Reflection.of[Root]

  private[json] def isRoot(d: ClassDescriptor[?]): Boolean = d.isSubclassOf(rootDescriptor)

  private[json] def uuid(id: Any): Option[UUID] = id match
    case u: UUID   => Some(u)
    case s: String => scala.util.Try(UUID.fromString(s)).toOption
    case _         => None

  /** The ORM's identities for a mapper: `id` for every entity, root or owned (6.8, 4.3.1). Since 1.1 (WP7) also its
    * references through the mapper's reference SPI ([[RefAdapter]], XR-O4) and `@Owner` members as owner pointers
    * (XR-O6): an owner pointer is never read from a document and written only where a view names it, as the owner's
    * identity. A reference without a codec is written as `null` or `{"id": …}` and read through the resolver's rounds;
    * an application that registers [[ref]] for a reference type keeps 1.0's form for it (the id as a string), since a
    * codec for the applied type wins (D-W1).
    *
    * `id` and `version` are bound under every binding mode, `BindingMode.Annotated` included (1.1, F-C4-5).
    *
    * This is the server's mapper: it registers the version hook, so a version is never taken from a document. A client
    * (a frontend sharing the model, a JAX-RS client) that reads objects from the server's answers must take their
    * versions, and uses [[configureClient]].
    */
  def configure(builder: JsonMapper.Builder): JsonMapper.Builder = configure(builder, versions = true)

  /** The mapper of a client of the ORM's server (1.1, A-O14; the audit thread's run of 2026-12-08): the identities, the
    * reference adapter and the owner pointers of [[configure]], without the version hook, so that an object read from
    * the server's answer carries the server's version and its next save is not refused as stale. The same as
    * `configure(builder, versions = false)`.
    */
  def configureClient(builder: JsonMapper.Builder): JsonMapper.Builder = configure(builder, versions = false)

  /** [[configure]], with the mapper's version hook (since 1.1, WP21, the mapper's `Builder.version`) where `versions`:
    * `version` of every root is the mapper's version, so that even a direct `mapper.prepare` refuses a document read at
    * another version (its problem `stale`, under every input rule) and never writes a version from a document. Without
    * it the mapper treats `version` as any read-only member (1.0), and only [[prepare]] checks it.
    */
  def configure(builder: JsonMapper.Builder, versions: Boolean): JsonMapper.Builder =
    val b = bound(builder.identity[Entity](_.id).reference(RefAdapter).ownerPointer[Owner])
    if versions then b.version[Root](_.version) else b

  private val entityDescriptor = Reflection.of[Entity]

  /** `Entity.id` and `Root.version` bound under every binding mode (1.1, F-C4-5): the base classes carry no mapper
    * annotation, so under `BindingMode.Annotated` neither was bound, a document had no identity and references could
    * not be read. Each is bound under its own name unless the application named it already (`bind[Entity](_.name(_.id,
    * "uuid"))`): its name stands, before `configure` or after it (the later rule for one class wins), and binding it
    * once more is no error.
    */
  private def bound(builder: JsonMapper.Builder): JsonMapper.Builder =
    val withId =
      if builder.memberNames.name(entityDescriptor, "id") != "id" then builder
      else builder.bind[Entity](_.name(_.id, "id"))
    if withId.memberNames.name(rootDescriptor, "version") != "version" then withId
    else withId.bind[Root](_.name(_.version, "version"))

  /** A change the mapper refused as `stale` (its version hook, [[configure]]) as the ORM's [[StaleAggregate]] for `root`,
    * so that `orm-rs` answers 409; any other change as it is.
    */
  def refuseStale[T](change: PreparedChange[T], root: Root): PreparedChange[T] =
    change.problems.all.find(_.code == "stale").foreach { p =>
      val entity = Reflection.registry.forClass(root.getClass).fold(root.getClass.getName)(_.name)
      val sent   = p.parameters.get("version").map(String.valueOf).flatMap(_.toLongOption).getOrElse(-1L)
      throw new StaleAggregate(entity, root.id.get, sent, s"the document was read at version $sent, the aggregate is at ${root.version.get}")
    }
    change

  /** What a document's version asks of the root it changes (1.1, WP21, F-OV1). The mapper treats `version` as read-only
    * and, under lenient rules, only notes a version the document carries; the save checks the root's version in
    * memory, which is the current one when the root was loaded in the same request. So a client's stale version is
    * caught here, against the loaded root, before the mapper plans anything.
    */
  enum VersionCheck:
    /** The default: a version in the document must be the root's, else [[StaleAggregate]]; a document without one is
      * applied as in 1.0 (the save's check against the database is all there is).
      */
    case IfPresent

    /** The document must carry the root's version: without one [[VersionRequired]], another [[StaleAggregate]]. */
    case Required

    /** 1.0's behaviour: the document's version is not looked at. */
    case Off

  /** Compares the version `document` carries under `key` (a JSON number, or a string where the mapper writes longs as
    * strings) with `target`'s, as `check` says: a different one is [[StaleAggregate]], before anything is written. A
    * new root (version -1) is not checked.
    */
  def checkVersion(document: Json, target: Root, check: VersionCheck = VersionCheck.IfPresent, key: String = "version"): Unit =
    val current = target.version.get
    if check != VersionCheck.Off && current >= 0 then
      def entity = Reflection.registry.forClass(target.getClass).fold(target.getClass.getName)(_.name)
      val sent: Option[Json] = document match
        case o: Json.Obj => o.get(key)
        case _           => None
      val value: Option[Long] = sent.flatMap {
        case n: Json.Num => scala.util.Try(n.toBigDecimal.toLongExact).toOption
        case Json.Str(s) => s.toLongOption
        case _           => None
      }
      (sent, value) match
        case (None, _) =>
          if check == VersionCheck.Required then
            throw new VersionRequired(entity, target.id.get, s"send the version read (\"$key\": $current)")
        case (Some(j), None) => throw new VersionRequired(entity, target.id.get, s"\"$key\" is ${j.render}, not a version")
        case (_, Some(v)) if v != current =>
          throw new StaleAggregate(entity, target.id.get, v, s"the document was read at version $v, the aggregate is at $current")
        case _ => ()

  /** The mapper's `prepare` after [[checkVersion]]: the ORM's way to change a loaded root from a client's document. */
  def prepare[T <: Root](mapper: JsonMapper, document: Json, target: T, view: View[T], check: VersionCheck = VersionCheck.IfPresent,
                         options: MergeOptions = MergeOptions.default)(using TypeToken[T]): PreparedChange[T] =
    checkVersion(document, target, check)
    mapper.prepare(document, target, view, options)

  /** A patch's `prepare` after [[checkVersion]] on its document. */
  def prepare[T <: Root](mapper: JsonMapper, patch: Patch[T], target: T, check: VersionCheck): PreparedChange[T] =
    checkVersion(patch.json, target, check)
    mapper.prepare(patch, target)

  /** The mapper's adapter for [[Ref]] (XR-O4, WP7): never loads; `of` takes what the resolver answered, a root the
    * session holds, as a loaded reference.
    */
  object RefAdapter extends ReferenceAdapter[Ref[?]]:
    val referenceClass: ClassDescriptor[?]        = Reflection.of[Ref[Root]]
    def id(reference: Ref[?]): Option[Any]        = reference.id
    def loaded(reference: Ref[?]): Option[AnyRef] = if reference.isLoaded then Some(reference.get.asInstanceOf[AnyRef]) else None
    def empty: Ref[?]                             = Ref.empty[Root]
    def of(target: AnyRef): Ref[?]                = Ref.of(target.asInstanceOf[Root])
    override def toString: String                 = "OrmJson.RefAdapter"

  /** A reference as its id (4.3.1): an empty one writes `null`, another its id; writing never loads. Reading takes an
    * id only where `accept` permits it, since a reference read from a document bypasses the resolver: by default no
    * document changes a reference, and the application changes them through an explicit input model with its own
    * authorised lookups. Register one per referenced class: `builder.codec[Ref[Customer]](OrmJson.ref())`. Since 1.1
    * it also reads the mapper's form `{"id": …}`, so that clients can move to it before the server does (D-W1); without
    * this codec a reference goes through the resolver instead ([[configure]]).
    */
  def ref[T](accept: Option[UUID] => Boolean = _ => false): JsonCodec[Ref[T]] = new JsonCodec[Ref[T]]:
    def encode(value: Ref[T]): Json = value.id.fold(Json.Null)(id => Json.Str(id.toString))
    def decode(json: Json): Either[String, Ref[T]] = json match
      case Json.Null => if accept(None) then Right(Ref.empty[T]) else Left("reference-read-only")
      case Json.Str(s) =>
        uuid(s) match
          case Some(id) if accept(Some(id)) => Right(Ref[T](id))
          case Some(_)                => Left("reference-read-only")
          case None                   => Left("not a UUID")
      case o: Json.Obj if o.fields.size == 1 && o.get("id").exists(_.isInstanceOf[Json.Str]) => decode(o.get("id").get)
      case _ => Left("a reference is an id, {\"id\": …} or null")
    override def schema: Json = Json.Obj("type" -> Json.Arr.of(Json.Str("string"), Json.Str("null")), "format" -> Json.Str("uuid"))
