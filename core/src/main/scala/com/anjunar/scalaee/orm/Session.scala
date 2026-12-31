package com.anjunar.scalaee.orm

import java.util.UUID

import scala.collection.mutable

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.core.{CollectionMapping, LinkMapping, LiveQueries, Codec, ColumnMapping, Compiled, CountingCompiled, EntityMapping, Mapping, QueryCompiler, Reads, RefBinder, RowReader, Schema, SchemaDef, Statements, AggregateStatements, ValueDiff, ValueSnapshot, WriteCheck, WriteStep, Writes}
import com.anjunar.scalaee.orm.spi.{BoundText, ConnectionSource, DbConnection, Dialect, FailureKind, SqlFailure, Validator}
import com.anjunar.scalaee.property.{Observable, Property, ReadOnlyListProperty, ReadOnlySetProperty}
import com.anjunar.scalaee.property.path.{PathStep, PropertyPath}
import com.anjunar.scalaee.property.resolution.PropertyResolver
import com.anjunar.scalaee.reflection.{ClassDescriptor, ClassKind, Reflection, TypeToken}

/** The application-scoped part (4.1): the mapping model, the statement texts, the connection source, the
  * validation that runs before every save (8.3) and the observers that hear of every save (8.4). `dialect` is the SQL
  * the database speaks (Q-O16, 14.4): PostgreSQL, the default and in 1.0 the only one; the rest of the API names none.
  */
final class Database(val source: ConnectionSource, val defaultBatchSize: Int = 1, val validator: Validator = Validator.none,
                     val observers: Seq[SaveObserver] = Nil, val locales: Seq[String] = Nil,
                     val dialect: Dialect = Dialect.postgresql):
  val mapping: Mapping = new Mapping(new PropertyResolver)
  @volatile private var unitListeners: Vector[UnitOfWork => Unit] = Vector.empty

  /** Hears every [[UnitOfWork]] of this database as it opens, on the request's own execution (1.1, WP10,
    * docs/uow/design.md 6.1): the CDI module attaches it to the request's `CurrentSession`, whichever integration (the
    * servlet filter, the REST provider) opened it. A listener's exception ends the unit before it is used.
    */
  def onUnitOfWork(listener: UnitOfWork => Unit): Unit = synchronized { unitListeners = unitListeners :+ listener }

  private[orm] def unitOpened(unit: UnitOfWork): Unit = unitListeners.foreach(_(unit))

  @volatile private var developmentSink: (String => Unit) | Null = null

  /** The development mode (4.1 rule 2, R-O6; 1.1, WP19): when a session closes, every root it loaded that differs from
    * its snapshot and was not saved is reported to `report`, one line per root with its changed paths, as is the
    * session's statement count. Closing still writes nothing: code written for a flush at commit learns that it must
    * `save`. Off by default; it costs a diff per loaded root at each close. `null` turns it off.
    */
  def developmentMode(report: (String => Unit) | Null): Unit = developmentSink = report

  private[orm] def development: (String => Unit) | Null = developmentSink

  private val texts    = mutable.HashMap.empty[String, AggregateStatements]

  /** The statements of a root's aggregate; a variant of a hierarchy uses its base's (3.5). */
  def statements(root: EntityMapping): AggregateStatements = synchronized:
    val b = root.base
    texts.getOrElseUpdate(b.descriptor.id.value, dialect.statements(b, locales))

  private val compilers = mutable.HashMap.empty[String, QueryCompiler]

  def compiler(root: EntityMapping): QueryCompiler = synchronized:
    compilers.getOrElseUpdate(root.descriptor.id.value, dialect.compiler(root, locales))

  private val bound = mutable.HashMap.empty[(String, Int, Boolean), BoundText]

  /** A statement's text with the tenant, locale and space tokens as parameters after `params` (8.1, 8.2, 8.1.1), once
    * per text; for a session that reads `everySpace` a text of its own, without the space's condition.
    */
  private[orm] def bind(sql: String, params: Int, everySpace: Boolean): BoundText = synchronized:
    bound.getOrElseUpdate((sql, params, everySpace), dialect.bind(sql, params, everySpace))

  def mappingOf(d: ClassDescriptor[?]): EntityMapping = synchronized(mapping.of(d))

  private var tenantTablesFound: Set[String] | Null = null

  /** The tables of every described, concrete, tenant-scoped root (8.1) and of what it owns, found once: what an undeclared `sql"…"` in a
    * session of a tenant may not name (D4).
    */
  private[orm] def tenantTables: Set[String] = synchronized:
    if tenantTablesFound == null then
      tenantTablesFound = Reflection.registry.classes.iterator
        .filter(c => c.kind == ClassKind.Class && !c.modifiers.isAbstract && mapping.isRoot(c) &&
          (Mapping.annotatedUp[TenantScoped](c) || scala.util.Try(mapping.of(c).tenantScoped).getOrElse(false)))
        .flatMap(c => scala.util.Try(aggregateTables(mapping.of(c))).getOrElse(Vector.empty))
        .toSet
    tenantTablesFound.nn

  /** The described, concrete roots with a space (8.1.1), a hierarchy by its base. A class whose mapping cannot be made is
    * left out, as in `tenantTables`; `ormValidate` names it.
    */
  private def spaceMappings: Vector[EntityMapping] =
    val bySource = TableSource.discovered.exists(_.isSpaceScoped) // else no class without the annotation needs its mapping for this
    Reflection.registry.classes.iterator
      .filter(c => c.kind == ClassKind.Class && !c.modifiers.isAbstract && mapping.isRoot(c) &&
        (bySource || Mapping.annotatedUp[SpaceScoped](c)))
      .flatMap(c => scala.util.Try(mapping.of(c)).toOption).filter(_.spaceScoped).map(_.base)
      .toVector.distinctBy(_.descriptor.id.value).sortBy(_.table)

  /** The tables of every space-scoped root and of what it owns (8.1.1), found once, before the first session: what
    * `sql"…"` may name only where it is declared, and a fragment inside a query never.
    */
  private[orm] def spaceTables: Set[String] =
    val known = mapping.spaceTables
    if known != null then known.nn
    else synchronized:
      if mapping.spaceTables == null then
        mapping.spaceTables = spaceMappings.flatMap(m => scala.util.Try(aggregateTables(m)).getOrElse(Vector.empty)).toSet
      mapping.spaceTables.nn

  /** Every root whose aggregate belongs to a space (2.1, 8.1.1), as the application's described classes have them, a
    * hierarchy by its base: for what is done to a whole space whatever features there are, such as its export
    * (`Session.queryOf`); `Session.deleteSpace` deletes one. Each root comes before those it refers to. Of roots that
    * refer to each other in a circle, one that no required reference of the others names comes first.
    */
  def spaceRoots: Vector[ClassDescriptor[?]] = synchronized(new core.SpaceOrder(spaceMappings).roots.map(_.descriptor))

  /** Those of `roots` that have a space, in `spaceRoots`' order, with the statements that empty one. */
  private[orm] def spaceOrder(roots: Seq[ClassDescriptor[?]]): core.SpaceOrder = synchronized:
    new core.SpaceOrder(roots.map(mapping.of(_).base).filter(m => m.isRoot && m.spaceScoped).distinctBy(_.table).sortBy(_.table).toVector)

  /** A root's table and the tables of everything it owns, at any depth (3.1) and its link tables (WP11); each carries the
    * tenant column (8.1) and the space column (8.1.1) where the root has them.
    */
  private[orm] def aggregateTables(m: EntityMapping): Vector[String] =
    (m.table +: (m.base.linkTree.map(_.table) ++ m.base.tree.map(_.element.table))).distinct

  /** A session (4.1). `readOnly`: what it loads carries no snapshot to diff against, and `save` refuses it (4.2).
    * `scope`: the tenant (8.1), the locale (8.2) and the space (8.1.1) the session works in. One that reads every space
    * (`SessionScope.everySpace`) is read-only whatever `readOnly` says.
    */
  def openSession(readOnly: Boolean = false, scope: SessionScope = SessionScope()): Session =
    spaceTables
    new Session(this, readOnly || scope.everySpace, scope)

  /** A session of a tenant and a locale for `body`, closed after it (4.1, 8.1, 8.2). */
  def sessionIn[A](scope: SessionScope)(body: Session ?=> A): A =
    val s = openSession(scope = scope)
    try body(using s)
    finally s.close()

  /** A session for `body`, closed after it (4.1). Closing writes nothing. */
  def session[A](body: Session ?=> A): A =
    val s = openSession()
    try body(using s)
    finally s.close()

  /** A read-only session for `body` (4.2). */
  def readOnlySession[A](body: Session ?=> A): A =
    val s = openSession(readOnly = true)
    try body(using s)
    finally s.close()

  /** Runs `body` now and again whenever committed work changed something of what it read, until the answer is closed
    * (1.2, 8.5): `db.live { show(Session.current.query[Task].list) }`. See [[LiveQuery]].
    */
  def live(body: Session ?=> Unit): LiveQuery = liveIn(SessionScope())(body)

  /** [[live]] for a tenant, a locale and a space (8.1, 8.2, 8.1.1): another tenant's rows are not its, nor another
    * space's. Not for a scope that reads every space.
    */
  def liveIn(scope: SessionScope)(body: Session ?=> Unit): LiveQuery =
    if scope.everySpace then throw new IllegalArgumentException("a live query reads one space, not every space of its tenant (8.1.1)")
    val query = new LiveQuery(this, scope, body)
    liveQueries.add(query)
    query

  /** How this database's live queries run. */
  @volatile var liveSettings: LiveSettings = LiveSettings()

  private[orm] val liveQueries = new LiveQueries(this)

  /** Hears what the sessions of this database commit, after each commit, on the session's thread (1.2, 8.5): to tell
    * another process, or to drop what a cache keeps. Unlike a [[SaveObserver]] it hears of bulk statements too, and gets
    * tables and ids, no values. Not of what `changed` tells. Until the answer is closed.
    */
  def onChange(listener: DataChange => Unit): AutoCloseable = liveQueries.listen(listener)

  /** Tells the live queries of a change that no session of this database committed: another process did, or a program that
    * is not on this ORM. `DataChange.everything` where it is not known what.
    */
  def changed(change: DataChange): Unit = liveQueries.heard(change)

  private val beforeSaves = mutable.HashMap.empty[String, Boolean]
  private val beforeSaveDescriptor = Reflection.of[BeforeSave]

  /** Whether a class of `base`'s aggregate (its variants and its owned entities' included) is a `BeforeSave` (1.1, WP14):
    * only then does a save diff the aggregate once more before it writes.
    */
  private[orm] def hasBeforeSave(base: EntityMapping): Boolean = synchronized:
    beforeSaves.getOrElseUpdate(base.descriptor.id.value, {
      def withVariants(x: EntityMapping) = x +: x.variants
      val all = withVariants(base).flatMap(x => x +: x.tree.flatMap(c => withVariants(c.element)))
      all.exists(_.descriptor.isSubclassOf(beforeSaveDescriptor))
    })

  /** The schema the mapping implies for the aggregates of `roots` (9); the schema module compares it with a database. */
  def schema(roots: ClassDescriptor[?]*): SchemaDef = synchronized(Schema.derive(mapping, roots, locales))

  /** The foreign keys the mapping of `model`'s aggregates gives the database that name `target`'s table (1.1, WP22,
    * G10): which table and column of which root's aggregate refers to it, and whether a delete of the row it names
    * cascades to it. From the model, not the catalogue; `target` is a root or an owned entity. With
    * `Session.isReferenced` a caller asks whether a row still names one of `target`'s rows before it deletes it.
    */
  def referencesTo(target: ClassDescriptor[?], model: ClassDescriptor[?]*): Vector[ForeignKey] = synchronized:
    val table  = mapping.of(target).table
    val tables = Schema.derive(mapping, model, locales).tables.map(t => t.name -> t).toMap
    val roots  = model.map(mapping.of).filter(_.isRoot).map(_.base).distinctBy(_.descriptor.id.value)
    val keys = for
      r  <- roots
      t  <- aggregateTables(r)
      td <- tables.get(t).toSeq
      c  <- td.constraints if c.kind == core.ConstraintKind.ForeignKey && c.references.contains(table)
    yield ForeignKey(r.descriptor, t, c.columns.last, table, c.cascade, td.columns.exists(_.name == Statements.TenantColumn), c.source)
    keys.distinctBy(k => (k.table, k.column)).toVector

  /** Whether the database answers (1.1, WP22): a connection of the source runs the dialect's `ping`; a failure is
    * thrown and the connection given back as broken. For a readiness check, so that an application sends no SQL text.
    */
  def ping(): Unit =
    val c      = source.lease()
    var broken = true
    try
      c.query(dialect.ping, Nil)
      broken = false
    finally c.release(broken)

  /** Creates the schema of `roots` afresh, for laboratories and tests: drops their tables first, with their data. */
  def recreateSchema(roots: ClassDescriptor[?]*): Unit =
    val s = schema(roots*)
    val c = source.lease()
    try
      for t <- s.tables.reverse do c.query(dialect.dropTable(t.name), Nil)
      for d <- dialect.create(s) do
        try c.query(d, Nil)
        catch case f: SqlFailure => throw new DatabaseError(f.sqlState, s"${f.getMessage} in: $d", f)
    finally c.release(false)

/** The tenant, the locale and the space of a session (8.1, 8.2, 8.1.1). A tenant-scoped aggregate needs the tenant; a
  * localized column is read and written in the locale, without one in the database's first locale; a space-scoped
  * aggregate needs the space, `SessionScope(tenant = Some("berlin"), space = Some(area))`.
  *
  * `everySpace` (2.1): the session reads across the spaces of its one tenant and writes nothing: every query, load,
  * owned collection, link and declared `sql"…"` drops the space's condition and no other. It is asked for by name,
  * `SessionScope.everySpace("berlin")`; a session without a space is another thing, one that no statement of a
  * space-scoped aggregate runs in. `Session.spaceOf` tells each root's space.
  */
final case class SessionScope(tenant: Option[String] = None, locale: Option[String] = None, space: Option[UUID] = None,
                              everySpace: Boolean = false):
  if tenant.isEmpty && (space.isDefined || everySpace) then
    throw new IllegalArgumentException("a space belongs to a tenant: name the tenant too (8.1.1)")
  if everySpace && space.isDefined then
    throw new IllegalArgumentException("a session reads one space or every space of its tenant, not both (8.1.1)")
  /** The scope of 2.0, without a space. */
  def this(tenant: Option[String], locale: Option[String]) = this(tenant, locale, None, false)
  /** The same space in another tenant or locale (2.0's copy). */
  def copy(tenant: Option[String], locale: Option[String]): SessionScope = new SessionScope(tenant, locale, space, everySpace)

object SessionScope:
  /** The scope of 2.0, without a space. */
  def apply(tenant: Option[String], locale: Option[String]): SessionScope = new SessionScope(tenant, locale, None, false)
  /** A session that reads across every space of `tenant` and writes nothing (2.1, 8.1.1). */
  def everySpace(tenant: String, locale: Option[String] = None): SessionScope =
    new SessionScope(Some(tenant), locale, None, everySpace = true)
  override def toString: String = "SessionScope"

/** The ORM's snapshot of an entity, root or owned (3.3): its columns as last read or written, and the state of each
  * owned collection. `readOnly`: loaded by a read-only session; no columns kept, and `save` refuses the aggregate.
  */

private[orm] final class EntitySnapshot(
    val columns: Columns,
    val collections: CollectionStates,
    val readOnly: Boolean = false
)

/** An owned collection's state (4.2): unloaded until first access; once loaded, the elements as last read or written.
  * An owned to-one entity (`Property[Option[E]]`) is always loaded: it is read with its owner.
  *
  * The holder itself is not loaded (Property 7.9, XR-O2): `unload(loader)` at hydration, and its first read or write,
  * whatever it is, calls the session's loader, which fills it. A write therefore always meets the loaded collection, and
  * the diff compares it with `elements`. `loaded` is the ORM's side of the same fact: set when the loader filled it.
  */
private[orm] final class CollectionState(val mapping: CollectionMapping, val session: Session, val root: Root):
  var loaded: Boolean                   = false
  var elements: Vector[ElementSnapshot] = Vector.empty

/** `mapping`: the element's class, a variant where its collection holds a hierarchy (3.5). */
private[orm] final class ElementSnapshot(val id: UUID, val position: Int, val columns: Columns, val mapping: EntityMapping)

/** The columns of a snapshot (3.3, G3-F3): the values as last read or written, kept as the property held them and
  * encoded only where a diff or a change needs their JSON. A column is unchanged where the property holds the very
  * value kept, or one with the same JSON; so the comparison means what comparing the JSON at read time meant, since
  * every value a codec takes is immutable.
  */
private[orm] final class Columns(cols: Vector[ColumnMapping], values: Array[Any]):
  private def index(c: ColumnMapping): Int =
    var i = 0
    while i < cols.size && !(cols(i) eq c) do i += 1
    if i < cols.size then i
    else
      i = 0
      while i < cols.size && cols(i).column != c.column do i += 1
      if i < cols.size then i else -1
  def contains(c: ColumnMapping): Boolean = index(c) >= 0
  /** The same columns with `c`'s kept value replaced (1.1, WP15: a forced version). */
  def withValue(c: ColumnMapping, value: Any): Columns =
    val copy = values.clone()
    copy(index(c)) = value
    new Columns(cols, copy)
  /** The kept value of `c`; `c` must be one of the columns. */
  def raw(c: ColumnMapping): Any = values(index(c))
  /** The kept value of `c` as JSON, `null` where the snapshot has no such column. */
  def json(c: ColumnMapping): Json =
    val i = index(c)
    if i < 0 then Json.Null else c.codec.recorded(values(i))
  /** Whether `owner` holds in `c` what the snapshot kept. */
  def same(c: ColumnMapping, owner: Any): Boolean =
    val i = index(c)
    i >= 0 && {
      val now = c.value(owner)
      val was = values(i)
      (now.asInstanceOf[AnyRef] eq was.asInstanceOf[AnyRef]) || c.codec.unchanged(was, now)
    }

private[orm] object Columns:
  val empty: Columns = new Columns(Vector.empty, new Array[Any](0))
  def of(cols: Vector[ColumnMapping], owner: Any): Columns =
    val values = new Array[Any](cols.size)
    var i      = 0
    while i < cols.size do
      values(i) = cols(i).value(owner)
      i += 1
    new Columns(cols, values)

/** The owned collections' states of one entity, by the collection's name, in the mapping's order (few per entity). */
private[orm] final class CollectionStates:
  private var names  = new Array[String](0)
  private var states = new Array[CollectionState](0)
  private def index(name: String): Int =
    var i = 0
    while i < names.length && names(i) != name do i += 1
    if i < names.length then i else -1
  def update(name: String, state: CollectionState): Unit =
    val i = index(name)
    if i >= 0 then states(i) = state
    else
      names = java.util.Arrays.copyOf(names, names.length + 1)
      states = java.util.Arrays.copyOf(states, states.length + 1)
      names(names.length - 1) = name
      states(states.length - 1) = state
  def get(name: String): Option[CollectionState] =
    val i = index(name)
    if i < 0 then None else Some(states(i))
  def apply(name: String): CollectionState =
    val i = index(name)
    if i < 0 then throw new NoSuchElementException(s"no collection $name") else states(i)

  // the many-to-many members' states (WP11), by the member's name
  private var linkNames  = new Array[String](0)
  private var linkStates = new Array[LinkState](0)
  def setLink(name: String, state: LinkState): Unit =
    val i = linkNames.indexOf(name)
    if i >= 0 then linkStates(i) = state
    else
      linkNames = java.util.Arrays.copyOf(linkNames, linkNames.length + 1)
      linkStates = java.util.Arrays.copyOf(linkStates, linkStates.length + 1)
      linkNames(linkNames.length - 1) = name
      linkStates(linkStates.length - 1) = state
  def link(name: String): Option[LinkState] =
    val i = linkNames.indexOf(name)
    if i < 0 then None else Some(linkStates(i))

/** A many-to-many member's state (1.1, WP11): unloaded until first access, as an owned collection (4.2); once loaded,
  * the target ids as last read or written, sorted (a list's in its order, WP11b).
  */
private[orm] final class LinkState(val mapping: LinkMapping, val session: Session, val root: Root):
  var loaded: Boolean    = false
  var ids: Vector[UUID]  = Vector.empty

/** A request's or a job step's unit of work (4.1): an identity map, at most one transaction, no connection between
  * operations. One direct-style API on every platform (Q-O5).
  */
final class Session private[orm] (val db: Database, val readOnly: Boolean = false, val scope: SessionScope = SessionScope()):
  /** How many owners or references one load step serves where no `@BatchSize` says (Q-O14). */
  var defaultBatchSize: Int = db.defaultBatchSize

  private val identity  = mutable.HashMap.empty[(String, UUID), Root]                // roots: one instance per id
  private val valueSnapshots = mutable.HashMap.empty[(String, UUID), ValueSnapshot]
  private val byMapping = mutable.LinkedHashMap.empty[String, mutable.ArrayBuffer[Entity]] // every entity read, for chunks
  private val pending   = mutable.HashMap.empty[String, mutable.LinkedHashSet[UUID]] // references read, targets not loaded
  private var closed    = false
  private var pinned: DbConnection | Null = null
  private var rollbackOnly                 = false
  private val provisional                  = mutable.ArrayBuffer.empty[() => Unit]
  private var txOptions: TransactionOptions | Null = null
  private var deadline                     = Long.MaxValue
  private val beforeHooks                  = mutable.ArrayBuffer.empty[() => Unit]
  private val afterHooks                   = mutable.ArrayBuffer.empty[Outcome => Unit]

  /** What this session reads, for the live query it runs (8.5). */
  private[orm] var reads: Reads | Null = null
  private var writes: Writes | Null    = null // of the running transaction, for live queries

  /** Statements this session sent, for the tests of 4.2 (one per load step, none on a second access). */
  var statementCount: Int = 0
  /** Nanoseconds spent waiting for statements (lease, round trip, reading the text rows), for the report beside the
    * statement count (R-O10).
    */
  var statementNanos: Long = 0L
  /** The statements as sent, newest last (for the report). */
  val log: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty

  // ---- running statements ------------------------------------------------------------------------------------------

  /** The text and the parameters to send: the tenant, the locale and the space bound where the text uses them (8.1,
    * 8.2, 8.1.1). `of` is the space, the session's unless a whole other one is deleted.
    */
  private def prepared(sql: String, params: Seq[String | Null], of: Option[UUID] = scope.space): (String, Seq[String | Null]) =
    val b = db.bind(sql, params.size, scope.everySpace)
    if !b.tenant && !b.locale && !b.space then (b.sql, params)
    else
      val tenant =
        if b.tenant then Seq(scope.tenant.getOrElse(throw new IllegalStateException(
          "a statement of a tenant-scoped aggregate needs a session with a tenant (8.1): db.session(SessionScope(tenant = …))")))
        else Nil
      val locale =
        if b.locale then Seq(scope.locale.orElse(db.locales.headOption).getOrElse(throw new IllegalStateException(
          "a localized column needs the session's locale or the database's locales (8.2)")))
        else Nil
      val space =
        if b.space then Seq(of.getOrElse(throw new IllegalStateException(
          if scope.everySpace then "a session that reads every space writes none (8.1.1)"
          else "a statement of a space-scoped aggregate needs a session with a space (8.1.1): " +
            "SessionScope(tenant = …, space = …); SessionScope.everySpace(…) reads across them")).toString)
        else Nil
      (b.sql, params ++ tenant ++ locale ++ space)

  private def run(sql: String, params: Seq[String], onError: SqlFailure => Throwable = defaultError,
                  of: Option[UUID] = scope.space): Vector[String | Null] =
    checkDeadline()
    if reads != null then reads.nn.statement(sql)
    val (text, ps) = prepared(sql, params, of) // refused here, it is not sent
    statementCount += 1
    log += sql.linesIterator.next()
    val t0      = System.nanoTime()
    val c       = pinned
    val leased  = if c == null then db.source.lease() else c
    var broken  = false
    try leased.query(text, ps.asInstanceOf[Seq[String]])
    catch
      case f: SqlFailure =>
        if c != null then rollbackOnly = true
        throw onError(f)
      case t: Throwable =>
        broken = true
        if c != null then rollbackOnly = true
        throw t
    finally
      if c == null then leased.release(broken)
      statementNanos += System.nanoTime() - t0

  /** `run` for a statement that reads the aggregates `ids` of the root's table `table` and nothing else: a live query runs
    * again for them, not for each change of the table (8.5).
    */
  private def runFor(table: String, ids: Iterable[UUID], sql: String, params: Seq[String]): Vector[String | Null] =
    val all = reads
    if all == null then run(sql, params)
    else
      all.nn.aggregates(table, ids)
      reads = null
      try run(sql, params)
      finally reads = all

  /** The row `id` of `m`'s table, as `columns` of it answer it in JSON: this tenant's and this space's (8.1, 8.1.1). */
  private def readRow(m: EntityMapping, id: UUID, columns: String, what: => String): Option[String | Null] =
    checkOpen(what)
    checkMayWait(what)
    val text   = db.dialect.rowsAsJson(s"select $columns from ${m.quotedTable} where ${m.id.quoted} = ${db.dialect.placeholder(1)}" +
      Statements.inScope(m, m.quotedTable).map(" and " + _).mkString)
    val params = Seq(id.toString)
    (if m.isRoot then runFor(m.base.table, Seq(id), text, params) else run(text, params)).headOption

  /** Tells the live queries what was written: now, or with the running transaction's commit (8.5). */
  private[orm] def wrote(what: Writes => Unit): Unit =
    if pinned != null then
      if writes == null then writes = new Writes(scope.tenant, scope.space)
      what(writes.nn)
    else if db.liveQueries.listening then
      val w = new Writes(scope.tenant, scope.space)
      what(w)
      db.liveQueries.committed(w)

  private def defaultError(f: SqlFailure): Throwable = db.dialect.failure(f) match
    case FailureKind.Unique =>
      val named = f.constraint.orElse(db.dialect.uniqueColumns(f).flatMap((t, cols) =>
        db.synchronized(Schema.uniqueKeyOn(db.mapping, t, cols, db.locales))))
      new UniqueViolation(named.getOrElse("?"), f)
    case FailureKind.LockNotAvailable => new LockNotAvailable("?", f)
    case _                  => new DatabaseError(f.sqlState, f.getMessage, f)

  /** On a delete, a violated foreign key is a row that still refers to it (4.4). */
  private def deleteError(f: SqlFailure): Throwable =
    if db.dialect.failure(f) == FailureKind.ForeignKey then new StillReferenced(f.constraint.getOrElse("?"), f) else defaultError(f)

  /** Ids as the parameter of `loadRoots` and a load step, in the dialect's form. */
  private def uuidArray(ids: Iterable[UUID]): String = db.dialect.ids(ids)

  // ---- mapping and identity -----------------------------------------------------------------------------------------

  private def mappingOf(entity: Any): EntityMapping =
    db.mappingOf(Reflection.ofInstance(entity.asInstanceOf[AnyRef]).getOrElse(
      throw new MappingException(s"${entity.getClass.getName} is not described by Reflection")))

  /** The class of `x` where `m` is a hierarchy's base (3.5), else `m`. */
  private def actual(m: EntityMapping, x: Any): EntityMapping = if m.isHierarchyBase then mappingOf(x) else m

  /** A variant's discriminator, for the JSON of a written row (3.5). */
  private def discriminated(m: EntityMapping): Seq[(String, Json)] =
    m.discriminatorColumn.map(d => d -> Json.Str(m.discriminatorValue.get)).toSeq

  /** The class a row of `rowM`'s table holds: by the discriminator after the columns in a hierarchy (3.5). */
  private def classOf(rowM: EntityMapping, values: Vector[Json]): EntityMapping =
    if !rowM.isHierarchyBase then rowM
    else values(rowM.columns.size) match
      case Json.Str(v) => rowM.variantFor(v)
      case other       => throw new IllegalStateException(s"${rowM.descriptor.name}: a row without a discriminator ($other)")

  private def snapshotOf(e: Entity): EntitySnapshot | Null = e.ormSnapshot match
    case s: EntitySnapshot => s
    case _                 => null // none yet, or `Detached`

  private def checkOpen(what: => String): Unit =
    if closed then throw new NotLoaded(what, "the session is closed")

  /** Q-O13: no statement inside `Property.batch`, a delivery or a derived value's body (`Property.inPropagation`). */
  private def checkMayWait(what: => String): Unit =
    if Property.inPropagation then throw new LoadInBatch(what)

  /** Reads the rows the database returns (G3-F3); the session is confined to one thread (4.1). */
  private val rowReader = new RowReader

  private val binder: RefBinder = new RefBinder:
    def bind(target: EntityMapping, id: UUID): Ref[?] =
      if target.immutable then Ref.bound[Any](id, key => valueById(target, key))
      else
        if !identity.contains((target.table, id)) then pending.getOrElseUpdate(target.table, mutable.LinkedHashSet.empty) += id
        Ref.bound[Root](id, key => resolveReference(target, key))
    override def deferred(column: Codec.DeferredColumn, id: UUID): Deferred[?] =
      Deferred.stored[Any](s"${column.holder.nn.descriptor.name}.${column.column} of $id", () => readDeferred(column, id))

  /** A deferred column of one row (WP12b): one statement, through this session; NotLoaded once it is closed or the
    * row is gone. Not inside Property.batch (Q-O13).
    */
  private def readDeferred(column: Codec.DeferredColumn, id: UUID): Any =
    val m    = column.holder.nn
    val what = s"${m.descriptor.name}.${column.column} of $id"
    checkOpen(what)
    checkMayWait(what)
    readRow(m, id, s"${Mapping.quote(column.column)} as \"v\"", "deferred") match
      case None      => throw new NotLoaded(what, "the row is gone")
      case Some(row) =>
        val v = Json.parse(row.nn).asInstanceOf[Json.Obj].fields.collectFirst { case ("v", j) => j }.getOrElse(Json.Null)
        column.inner.decode(v, this.binder)
  /** `@Required` members (1.1, WP19): each empty one of the root and its loaded owned entities is a [[Violation]]; any
    * fails the save with [[ValidationFailed]] before any SQL. A collection that is not loaded is not read.
    */
  private def checkRequired(m: EntityMapping, root: Root): Unit =
    val found = Vector.newBuilder[Violation]
    def walk(em: EntityMapping, e: Any, path: String): Unit =
      val a = actual(em, e)
      for c <- a.columns if c.required && c.isEmpty(e) do
        found += Violation((if path.isEmpty then "" else path + ".") + c.name, "is required")
      for coll <- a.collections if coll.isLoaded(e) do
        val xs = coll.elements(e)
        val at = (if path.isEmpty then "" else path + ".") + coll.name
        if coll.holding == com.anjunar.scalaee.orm.core.Holding.One then xs.foreach(x => walk(coll.element, x, at))
        else xs.zipWithIndex.foreach((x, i) => walk(coll.element, x, s"$at[$i]"))
    walk(m, root, "")
    val vs = found.result()
    if vs.nonEmpty then throw new ValidationFailed(m.descriptor.name, root.id.get, vs)

  private def columnsOf(m: EntityMapping, e: Any): Columns =
    if readOnly then Columns.empty else Columns.of(m.columns, e)

  private def elementSnapshots(e: EntityMapping, xs: Vector[Any]): Vector[ElementSnapshot] =
    val b  = Vector.newBuilder[ElementSnapshot]
    val it = xs.iterator
    var i  = 0
    while it.hasNext do
      val x = it.next()
      val a = actual(e, x)
      b += new ElementSnapshot(e.idOf(x), i, if readOnly then Columns.empty else Columns.of(a.written, x), a)
      i += 1
    b.result()

  private def version(root: Root): Long =
    val snap = snapshotOf(root)
    if snap == null || snap.readOnly then root.version.get
    else
      val v = mappingOf(root).version.get
      snap.columns.raw(v).asInstanceOf[Long]

  // ---- loading (4.2) -----------------------------------------------------------------------------------------------

  /** The root, or `None` (4.2). One statement unless it is in the identity map. */
  def find[T <: Root](id: UUID)(using t: TypeToken[T]): Option[T] =
    checkOpen(s"find ${t.tpe.show}")
    val m = db.mappingOf(Reflection.of[T])
    identity.get((m.table, id)) match
      case Some(r) => Some(r).filter(m.accepts).map(_.asInstanceOf[T])
      case None    => loadRoots(m, Seq(id)).headOption.map(_.asInstanceOf[T])

  /** The root, or `NotFound`. `lock`: a locking load, inside a transaction (4.5): the lock, then the load; as
    * `get(id, LockWait.Wait)`.
    */
  def get[T <: Root](id: UUID, lock: Boolean = false)(using t: TypeToken[T]): T =
    if lock then get[T](id, LockWait.Wait)
    else find[T](id).getOrElse(throw new NotFound(Reflection.of[T].name, id))

  /** A locking load (1.1, WP15; 4.5): the root row locked as `lock` says, then the root loaded; `NotFound` if there is
    * none. `SkipLocked` is `find`'s. A root this session holds is answered if it is at the locked row's version, else
    * `StaleAggregate`: the session's copy is older than the row it locked.
    */
  def get[T <: Root](id: UUID, lock: LockWait)(using t: TypeToken[T]): T =
    if lock == LockWait.SkipLocked then throw new IllegalArgumentException("get skips no row: find(id, LockWait.SkipLocked)")
    find[T](id, lock).getOrElse(throw new NotFound(Reflection.of[T].name, id))

  /** A locking load that may find nothing (1.1, WP15): `None` where there is no such root, or, with `SkipLocked`, where
    * another transaction holds its row.
    */
  def find[T <: Root](id: UUID, lock: LockWait)(using t: TypeToken[T]): Option[T] =
    val m = db.mappingOf(Reflection.of[T])
    checkLockable(s"a locking load of ${m.descriptor.name}")
    val version = withLockTimeout(lock, m)(
      run(db.statements(m).lock + db.dialect.lockWait(lock), Seq(id.toString), lockError(m)).headOption)
    version.flatMap { v =>
      checkHeld(m, id, v.nn.toLong)
      find[T](id)
    }

  /** Locking loads and queries need a transaction that may write (1.1, WP15). */
  private def checkLockable(what: => String): Unit =
    checkOpen(what)
    if pinned == null then throw new IllegalStateException(s"$what needs a transaction (4.5)")
    if readOnly then throw new IllegalStateException(s"$what in a read-only session (4.2)")
    if txOptions.nn.readOnly then throw new IllegalStateException(s"$what in a read-only transaction (design 2.3)")

  /** A root this session holds must be at the version of the row just locked. */
  private def checkHeld(m: EntityMapping, id: UUID, version: Long): Unit =
    identity.get((m.table, id)).foreach { r =>
      if r.version.get != version then
        throw new StaleAggregate(m.descriptor.name, id, r.version.get, s"the locked row is at version $version; the session holds an older copy")
    }

  private def lockError(m: EntityMapping)(f: SqlFailure): Throwable =
    if db.dialect.failure(f) == FailureKind.LockNotAvailable then
      rollbackOnly = true
      new LockNotAvailable(m.descriptor.name, f)
    else defaultError(f)

  /** Runs `body` with the lock time-out of `wait` set for it, then the previous one restored (PostgreSQL's
    * `lock_timeout`, transaction-local).
    */
  private def withLockTimeout[A](wait: LockWait, m: EntityMapping)(body: => A): A = (wait, db.dialect.lockTimeout) match
    case (LockWait.Timeout(limit), Some((read, set))) =>
      val before = run(read, Nil).head
      run(set, Seq(s"${math.max(1L, limit.toMillis)}ms"))
      val a = body
      run(set, Seq(String.valueOf(before)))
      a
    case _ => body

  /** The roots a locking query locked (1.1, WP15): the locks first, then the roots loaded in a statement of their own,
    * so that what was waited for is what is read (4.5, E-O3); in the locking statement's order.
    */
  private[orm] def lockedRoots(m: EntityMapping, c: Compiled, wait: LockWait): Vector[Root] =
    checkLockable(s"a locking query of ${m.descriptor.name}")
    checkMayWait(s"a locking query of ${m.descriptor.name}")
    val keys = withLockTimeout(wait, m)(run(c.sql, c.params.asInstanceOf[Seq[String]], lockError(m))).map { k =>
      val s = k.nn
      val i = s.indexOf(':')
      (UUID.fromString(s.substring(0, i)), s.substring(i + 1).toLong)
    }
    for (id, v) <- keys do checkHeld(m, id, v)
    val missing = keys.map(_._1).filterNot(id => identity.contains((m.table, id)))
    if missing.nonEmpty then loadRoots(m, missing)
    keys.flatMap((id, _) => identity.get((m.table, id))).filter(m.accepts)

  /** The roots of the root class `root` with these ids that exist, by id: those this session holds, the others in one
    * statement (4.2). For callers that know the class only by its descriptor, such as the JSON mapper's resolver.
    */
  def findAll(root: ClassDescriptor[?], ids: Seq[UUID]): Map[UUID, Root] =
    checkOpen(s"findAll ${root.name}")
    val m             = db.mappingOf(root)
    if !m.isRoot then throw new IllegalArgumentException(s"${root.name} is not a root class (3.1)")
    val (held, other) = ids.distinct.partition(id => identity.contains((m.table, id)))
    val loaded        = if other.isEmpty then Vector.empty else loadRoots(m, other)
    (held.map(id => id -> identity((m.table, id))).filter(x => m.accepts(x._2)) ++ loaded.map(r => r.id.get -> r)).toMap

  private def loadRoots(m: EntityMapping, ids: Seq[UUID]): Vector[Root] =
    val rows = runFor(m.base.table, ids, db.statements(m).loadRoots, Seq(uuidArray(ids)))
    rows.map(r => hydrateRoot(m, rowReader.elements(r.nn))).filter(m.accepts)

  /** A root from a row of `m`'s table; in a hierarchy the class the row names (3.5), whatever `m` is. */
  private def hydrateRoot(m: EntityMapping, values: Vector[Json]): Root =
    val rowM = m.base
    val id   = rowM.id.codec.decode(values(0), binder).asInstanceOf[UUID]
    noteSpace(rowM, id, values)
    identity.get((m.table, id)) match
      case Some(r) => r // identity (4.1 rule 1): the instance this session holds, with its local edits
      case None =>
        val am = classOf(rowM, values)
        val e  = am.newInstance().asInstanceOf[Root]
        fill(rowM, am, e, values, e)
        identity((m.table, id)) = e
        pending.get(m.table).foreach(_ -= id)
        e

  /** The spaces of the roots this session read across every space (8.1.1): the last value of their rows. */
  private val spaces = mutable.HashMap.empty[(String, UUID), UUID]
  private def noteSpace(rowM: EntityMapping, id: UUID, values: Vector[Json]): Unit =
    if scope.everySpace && rowM.spaceScoped then
      spaces((rowM.table, id)) = Codec.Uuid.decode(values.last, binder).asInstanceOf[UUID]

  /** The space `root` belongs to (2.1, 8.1.1); `None` where its class has none. In a session of one space it is that one;
    * one that reads every space knows it of each root it loaded, and refuses another with an `IllegalArgumentException`.
    */
  def spaceOf(root: Root): Option[UUID] = spaceIn(mappingOf(root), root.id.get)

  /** The same for a constructor value, a case class with a table (2.0). */
  def spaceOfValue[T](value: T)(using TypeToken[T]): Option[UUID] =
    val m = valueMapping[T]
    spaceIn(m, actual(m.base, value).idOf(value))

  private def spaceIn(m: EntityMapping, id: UUID): Option[UUID] =
    if !m.spaceScoped then None
    else if !scope.everySpace then scope.space
    else Some(spaces.getOrElse((m.base.table, id), throw new IllegalArgumentException(
      s"${m.descriptor.name} $id was not loaded by this session, so its space is not known (8.1.1)")))

  /** Writes a row into `e`: its columns, its owned to-one entities (read with it); its other collections not loaded,
    * each with the session's loader (Property 7.9). On a refresh a loaded collection is cleared first.
    */
  /** Writes a row into `e`, as [[fill]] says; `AfterLoad` runs at its end unless `afterLoad` is false: an element's runs
    * once the collection that holds it is filled, its owner pointer and its `@ListIndex` set (F-C4-6).
    */
  private def fill(rowM: EntityMapping, am: EntityMapping, e: Entity, values: Vector[Json], root: Root,
                   afterLoad: Boolean = true): Unit =
    val fresh = rowM.hasOwnerPointers && !hooked(e)
    val at = am.rowPositions // a variant's columns are some of its base's row (3.5)
    val cols = am.columns
    var i    = 0
    while i < cols.size do
      val c = cols(i)
      c.write(e, c.codec.decode(values(at(i)), binder))
      i += 1
    val states = new CollectionStates
    val k0     = rowM.columns.size + rowM.discriminatorColumn.size
    // the variant's collections: its base's and, since 1.1 (WP3), its own lists and sets; the eager ones are the base's
    for c <- (if am.isVariant then am.collections else rowM.collections) do
      val st = new CollectionState(c, this, root)
      if c.eager then
        val xs = values(k0 + rowM.eager.indexWhere(_ eq c)) match
          case Json.Arr(row) => Vector(hydrateElement(c.element, row, root))
          case _             => Vector.empty
        c.setElements(e, xs)
        for x <- xs do actual(c.element, x).setOwner(x, Some(e))
        xs.foreach(loaded)
        st.loaded = true
        st.elements = elementSnapshots(c.element, xs)
      else c.unload(e, () => loadCollection(e, st))
      states(c.name) = st
    for l <- rowM.links do
      val st = new LinkState(l, this, root)
      l.unload(e, () => loadLinks(e, st))
      states.setLink(l.name, st)
    if fresh then hookHolders(rowM, e)
    e.ormSnapshot = new EntitySnapshot(columnsOf(am, e), states, readOnly)
    byMapping.getOrElseUpdate(rowM.table, mutable.ArrayBuffer.empty) += e
    if afterLoad then loaded(e) // after the snapshot (1.1, WP14)

  /** `AfterLoad` of a loaded entity (1.1, WP14). */
  private def loaded(x: Any): Unit = x match
    case a: AfterLoad => a.afterLoad()
    case _            =>

  /** An owned entity from its row; its `AfterLoad` is the caller's, once the holding collection is filled (F-C4-6). */
  private def hydrateElement(m: EntityMapping, values: Vector[Json], root: Root): Entity =
    val am = classOf(m, values)
    val x  = am.newInstance().asInstanceOf[Entity]
    fill(m, am, x, values, root, afterLoad = false)
    x

  /** Sets the `@ListIndex` members of the aggregate's loaded lists from the lists (F-C4-6), before a save. */
  private def stampIndexes(m: EntityMapping, x: Entity): Unit =
    for c <- actual(m, x).collections if c.isLoaded(x) do
      var i = 0
      for y <- c.elements(x) do
        val ea = actual(c.element, y)
        if c.ordered then ea.setListIndex(y, i)
        stampIndexes(ea, y.asInstanceOf[Entity])
        i += 1

  /** The loader of an owned collection (Property 7.9): loads `owner`'s collection and the same collection of up to
    * `@BatchSize - 1` further owners of this session that still have it not loaded, in one statement (4.2, Q-O14), and
    * fills them. The owner is a root or an owned entity. Fails with `StaleAggregate` if the accessed owner's root
    * changed since it was loaded; other owners whose root changed stay not loaded. A failure leaves the accessed
    * collection not loaded, and its next access tries again.
    */
  private def loadCollection(owner: Entity, state: CollectionState): Unit =
    val c    = state.mapping
    val m    = c.owner
    val path = s"${c.path} of ${m.idOf(owner)}"
    checkOpen(path)
    checkAttached(owner, path)
    checkMayWait(path)
    val n = math.max(1, c.batchSize.getOrElse(defaultBatchSize))
    val others = byMapping.getOrElse(m.table, mutable.ArrayBuffer.empty).iterator
      .filter(o => !(o eq owner))
      .filter { o =>
        val s = snapshotOf(o)
        s != null && s.collections.get(c.name).exists(x => !x.loaded && (x.session eq this) && !c.isLoaded(o))
      }
      .distinct.take(n - 1).toVector
    val chunk = owner +: others
    val byId  = chunk.map(o => m.idOf(o) -> o).toMap
    val rm    = m.rootMapping
    val roots = state.root +: others.flatMap(o => Option(snapshotOf(o)).flatMap(_.collections.get(c.name)).map(_.root))
    val rows  = runFor(rm.table, roots.map(_.id.get), db.statements(rm).loadCollection(c), Seq(uuidArray(byId.keys)))
    val e     = c.element
    var found = false
    // one row per element, grouped by owner; a null element for an owner without elements (Statements.loadCollection)
    val grouped = mutable.LinkedHashMap.empty[UUID, (Long, mutable.ArrayBuffer[Json])]
    for row <- rows do
      val values = rowReader.elements(row.nn)
      val id     = m.id.codec.decode(values(0), binder).asInstanceOf[UUID]
      val entry  = grouped.getOrElseUpdate(id,
        (rm.version.get.codec.decode(values(1), binder).asInstanceOf[Long], mutable.ArrayBuffer.empty[Json]))
      if values(2) != Json.Null then entry._2 += values(2)
    for (id, (now, elementRows)) <- grouped do
      val o      = byId(id)
      val st     = snapshotOf(o).nn.collections(c.name)
      val was    = version(st.root)
      if o eq owner then found = true
      // a read-only session can save nothing: it takes the current rows (1.1, D-S4, WP16); a writing one would mix
      // two states of the aggregate
      if now != was && !readOnly then
        if o eq owner then
          throw new StaleAggregate(rm.descriptor.name, st.root.id.get, was, s"the root is at version $now; ${c.path} would mix two states")
      else if !st.loaded then fillCollection(c, o, st, elementRows.toVector.map(ej => hydrateElement(e, ej.asInstanceOf[Json.Arr].elements, st.root)))
    if !found then
      if readOnly then fillCollection(c, owner, state, Vector.empty) // deleted meanwhile: nothing is there now (D-S4)
      else throw new StaleAggregate(rm.descriptor.name, state.root.id.get, version(state.root), s"the root or this owner of ${c.path} was deleted")

  private def fillCollection(c: CollectionMapping, o: Entity, st: CollectionState, elements: Vector[Entity]): Unit =
    val e = c.element
    c.fill(o, elements)
    for x <- elements do actual(e, x).setOwner(x, Some(o))
    if c.ordered then elements.iterator.zipWithIndex.foreach((x, i) => actual(e, x).setListIndex(x, i))
    elements.foreach(loaded) // after the list is filled (F-C4-6)
    st.loaded = true
    st.elements = elementSnapshots(e, elements)

  /** The loader of a many-to-many member (1.1, WP11), as [[loadCollection]]: `owner`'s links and the same member's of
    * up to `@BatchSize - 1` further owners of this session that still have it not loaded, in one statement. The holder
    * gets references bound to this session, which load their targets in chunks as any other (Q-O14).
    */
  private def loadLinks(owner: Entity, state: LinkState): Unit =
    val l    = state.mapping
    val m    = l.owner
    val path = s"${l.path} of ${m.idOf(owner)}"
    checkOpen(path)
    checkAttached(owner, path)
    checkMayWait(path)
    val n = math.max(1, l.batchSize.getOrElse(defaultBatchSize))
    val others = byMapping.getOrElse(m.table, mutable.ArrayBuffer.empty).iterator
      .filter(o => !(o eq owner))
      .filter { o =>
        val s = snapshotOf(o)
        s != null && s.collections.link(l.name).exists(x => !x.loaded && (x.session eq this) && !l.isLoaded(o))
      }
      .distinct.take(n - 1).toVector
    val byId  = (owner +: others).map(o => m.idOf(o) -> o).toMap
    val rm    = m.rootMapping
    val roots = state.root +: others.flatMap(o => Option(snapshotOf(o)).flatMap(_.collections.link(l.name)).map(_.root))
    val rows  = runFor(rm.table, roots.map(_.id.get), db.statements(rm).loadLinks(l), Seq(uuidArray(byId.keys)))
    val grouped = mutable.LinkedHashMap.empty[UUID, (Long, mutable.ArrayBuffer[UUID])]
    for row <- rows do
      val values = rowReader.elements(row.nn)
      val id     = m.id.codec.decode(values(0), binder).asInstanceOf[UUID]
      val entry  = grouped.getOrElseUpdate(id,
        (rm.version.get.codec.decode(values(1), binder).asInstanceOf[Long], mutable.ArrayBuffer.empty[UUID]))
      values(2) match
        case Json.Str(t) => entry._2 += UUID.fromString(t)
        case _           => ()
    var found = false
    val target = l.target
    for (id, (now, ids)) <- grouped do
      val o   = byId(id)
      val st  = snapshotOf(o).nn.collections.link(l.name).get
      val was = version(st.root)
      if o eq owner then found = true
      if now != was && !readOnly then // D-S4 as in loadCollection
        if o eq owner then
          throw new StaleAggregate(rm.descriptor.name, st.root.id.get, was, s"the root is at version $now; ${l.path} would mix two states")
      else if !st.loaded then
        l.fill(o, ids.toVector.map(t => binder.bind(target, t)))
        st.loaded = true
        st.ids = if l.ordered then ids.toVector else ids.toVector.sorted
    if !found then
      if readOnly then
        l.fill(owner, Vector.empty)
        state.loaded = true
        state.ids = Vector.empty
      else throw new StaleAggregate(rm.descriptor.name, state.root.id.get, version(state.root), s"the root or this owner of ${l.path} was deleted")

  private def resolveReference(target: EntityMapping, id: UUID): Root =
    identity.get((target.table, id)) match
      case Some(r) => r
      case None =>
        val path = s"Ref(${target.descriptor.name} $id)"
        checkOpen(path)
        checkMayWait(path)
        val n     = math.max(1, target.batchSize.getOrElse(defaultBatchSize))
        val more  = pending.getOrElse(target.table, mutable.LinkedHashSet.empty).iterator.filter(_ != id).take(n - 1).toVector
        loadRoots(target, id +: more)
        identity.get((target.table, id)).filter(target.accepts).getOrElse(throw new NotFound(target.descriptor.name, id))

  /** Reads `root` again and overwrites its columns, its owned to-one entities and its snapshot; its collections become
    * unloaded (4.1 rule 1: only `refresh` overwrites state). `NotFound` if it was deleted. One statement.
    */
  def refresh[T <: Root](root: T): T =
    checkOpen(s"refresh ${root.id.get}")
    checkMayWait(s"refresh ${root.id.get}")
    val m    = mappingOf(root)
    val rows = runFor(m.base.table, Seq(root.id.get), db.statements(m).loadRoots, Seq(uuidArray(Seq(root.id.get))))
    if rows.isEmpty then throw new NotFound(m.descriptor.name, root.id.get)
    // one batch: a listener of a cleared collection hears of it after the collection was unloaded again (the caveat
    // of Q-O13: a listener that reads it then is in a delivery, and that load is refused with LoadInBatch)
    Property.batch(fill(m.base, m, root, rowReader.elements(rows.head.nn), root))
    if !identity.contains((m.table, root.id.get)) then identity((m.table, root.id.get)) = root
    root

  /** Runs a load-change-save block again on `StaleAggregate`, up to `attempts` times in all (4.5), for blocks without
    * outside effects. Before another attempt the identity map is emptied, so that the block, loading what it changes,
    * starts from the database's state.
    */
  def retrying[A](attempts: Int)(body: => A): A =
    if pinned != null then
      throw new IllegalStateException("retrying inside a running transaction cannot retry: put it around the transaction (design 2.5)")
    var left = attempts
    var result: Option[A] = None
    while result.isEmpty do
      try result = Some(body)
      catch
        case _: StaleAggregate if left > 1 && pinned == null =>
          left -= 1
          identity.clear(); byMapping.clear(); pending.clear()
    result.get

  /** Loads `owner`'s collection now, with the same chunking (4.2, Q-O13): for code that must not load later. */
  /** Loads `owner`'s collection now, with the same chunking (4.2, Q-O13), for code that must not load later, as before
    * a batch or a delivery: the same as the collection's `load()` (Property 7.9).
    */
  def load[T <: Entity](owner: T, member: T => Observable): Unit =
    member(owner) match
      case l: ReadOnlyListProperty[?] => l.load()
      case s: ReadOnlySetProperty[?]  => s.load()
      case _                          => throw new IllegalArgumentException("not an owned collection")

  // ---- queries (7) -------------------------------------------------------------------------------------------------

  /** A query for whole roots (7.3). Building it sends nothing. */
  def query[T <: Root](using t: TypeToken[T]): Query[T] =
    new Query[T](QueryBase(this, db.mappingOf(Reflection.of[T]), Vector.empty, Vector.empty, Vector.empty, None, None))

  /** Entry point for the case-class frontend. Its clauses are the same predicates and expressions as classic queries. */
  def valueSelection(sources: Vector[TypeToken[?]], predicates: Vector[Pred], sorts: Vector[Sort],
      limit: Option[Int], offset: Option[Int]): ValueSelection =
    val mappings = sources.map(t => db.mappingOf(Reflection.of(using t)))
    if mappings.isEmpty || !mappings.forall(_.isRoot) then throw new MappingException("a value selection requires mapped root sources")
    new ValueSelection(QueryBase(this, mappings.head, mappings.tail, predicates, sorts, limit, offset))

  /** The roots of the class `root`, for a caller that knows it only by its descriptor (2.1), as one that exports a whole
    * space goes through `Database.spaceRoots`.
    */
  def queryOf(root: ClassDescriptor[?]): Query[Root] =
    val m = db.mappingOf(root)
    if !m.isRoot || m.immutable then throw new IllegalArgumentException(s"${root.name} is not a root class with properties (3.1)")
    new Query[Root](QueryBase(this, m, Vector.empty, Vector.empty, Vector.empty, None, None))

  /** A bulk update of `T`'s table (7.3). */
  def update[T <: Root](using t: TypeToken[T]): Update[T] =
    new Update[T](this, db.mappingOf(Reflection.of[T]), Vector.empty, Vector.empty)

  /** The elements of `T`'s owned collection `collection`, a member of the root itself (1.1, WP15, D-S5; F-UP12):
    * `s.elements[User, EMail](_.emails).where((u, e) => …).list`. See [[Elements]].
    */
  inline def elements[T <: Root, E <: Entity](inline collection: T => Any)(using t: TypeToken[T], e: TypeToken[E]): Elements[T, E] =
    elementsNamed[T, E](PropertyPath[T](collection).steps)

  private[orm] def elementsNamed[T <: Root, E <: Entity](steps: Seq[PathStep])(using t: TypeToken[T], e: TypeToken[E]): Elements[T, E] =
    val m = db.mappingOf(Reflection.of[T])
    val name = steps match
      case Seq(PathStep.Member(n)) => n
      case _ => throw new MappingException(s"${m.descriptor.name}: elements(…) names one owned collection of the root, as _.lines")
    val coll = m.collections.find(_.name == name).getOrElse(
      throw new MappingException(s"${m.descriptor.name}.$name is no owned collection or entity (7.3)"))
    if !(coll.element.descriptor eq Reflection.of[E]) && !coll.element.descriptor.runtimeClass.isAssignableFrom(Reflection.of[E].runtimeClass) then
      throw new MappingException(s"${coll.path} holds ${coll.element.descriptor.name}, not ${Reflection.of[E].name}")
    new Elements[T, E](this, m, coll, Vector.empty, Vector.empty, Vector.empty, None, None)

  private[orm] def elementList(q: Elements[?, ?]): Vector[(Root, Any)] =
    val m = q.mapping
    val c = compilerOf(m).elementPairs(q.collection, q.preds, q.sorts, q.lim, q.off)
    checkOpen(s"elements of ${q.collection.path}")
    val pairs = queryRows(c).map(r => (m.id.codec.decode(r(0), binder).asInstanceOf[UUID],
      q.collection.element.id.codec.decode(r(1), binder).asInstanceOf[UUID]))
    if pairs.isEmpty then Vector.empty
    else
      val roots = new Query[Root](QueryBase(this, m, Vector.empty, Vector(Pred.In(Expr.Key[UUID](0), pairs.map(_._1).distinct)),
        Vector.empty, None, None)).list
      val byId = roots.map(r => r.id.get -> r).toMap
      pairs.flatMap { (rid, eid) =>
        byId.get(rid).flatMap(r => q.collection.elements(r).find(x => q.collection.element.idOf(x) == eid).map(x => (r, x)))
      }

  /** Runs an element write's statements in one transaction (or the caller's); answers the last one's count. */
  private[orm] def elementWrite(what: String, cs: Vector[Compiled]): Int =
    checkOpen(s"bulk write of $what")
    if readOnly then throw new IllegalStateException(s"bulk write of $what in a read-only session (4.2)")
    checkWritable(s"bulk write of $what")
    def body: Int =
      for c <- cs.init do run(c.sql, c.params.asInstanceOf[Seq[String]])
      val changed = queryCount(cs.last).toInt
      wrote(w => cs.foreach(c => w.statement(c.sql)))
      changed
    if pinned == null then transaction(body) else body

  /** A bulk delete of the roots that match (7.3); their owned rows go by cascade. Answers how many. Instances loaded
    * before are not touched; saving one is stale.
    */
  inline def deleteWhere[T <: Root](inline body: T => Pred)(using t: TypeToken[T]): Int =
    deleteMatching[T](com.anjunar.scalaee.property.path.PathCapture.rooted1[T, Pred](body))

  private[orm] def executeBulkDelete(m: EntityMapping, c: Compiled): Int =
    checkOpen(s"delete ${m.descriptor.name}")
    if readOnly then throw new IllegalStateException("delete in a read-only session (4.2)")
    checkWritable("deleteWhere")
    val rows = run(c.sql, c.params.asInstanceOf[Seq[String]], deleteError)
    wrote { w => w.table(m.base.table); w.deleted(m.base.table) }
    if c.isInstanceOf[CountingCompiled] then rows.size else rows.head.nn.toInt

  private[orm] def executeBulkUpdate(m: EntityMapping, c: Compiled): Int =
    checkOpen(s"update ${m.descriptor.name}")
    if readOnly then throw new IllegalStateException("update in a read-only session (4.2)")
    checkWritable("update")
    val changed = queryCount(c).toInt
    wrote(_.table(m.base.table))
    changed

  def deleteMatching[T <: Root](p: Pred)(using t: TypeToken[T]): Int =
    val m = db.mappingOf(Reflection.of[T])
    executeBulkDelete(m, compilerOf(m).delete(Seq(p)))

  /** The same for a caller that knows the class only by its descriptor (2.1): `raw(sql"true")` is every root the session
    * reaches, a space's all in a session of that space.
    */
  def deleteMatching(root: ClassDescriptor[?], p: Pred): Int =
    val m = db.mappingOf(root)
    if !m.isRoot then throw new IllegalArgumentException(s"${root.name} is not a root class (3.1)")
    executeBulkDelete(m, compilerOf(m).delete(Seq(p)))

  /** Deletes everything that the space `space` of the session's tenant holds, whatever the application's features are
    * (2.1, 8.1.1): the rows of every root in `Database.spaceRoots`, with what they own. Answers how many roots went. In
    * the running transaction, or in one of its own. The space need not be the session's: so an application deletes a
    * space together with the root of the tenant that it is named by.
    *
    * Roots of the space that refer to each other are no obstacle, also in a circle. A row without a space that still
    * refers to one of them is one: `StillReferenced`, and nothing is deleted. Instances loaded before are not touched;
    * saving one is stale.
    */
  def deleteSpace(space: UUID): Int = deleteSpace(space, db.spaceRoots)

  /** The same where the database has not every table that the described classes stand for: `model` is what its schema was
    * made of, and those of its roots that have no space are left alone.
    */
  def deleteSpace(space: UUID, model: Seq[ClassDescriptor[?]]): Int =
    checkOpen("deleteSpace")
    if readOnly then throw new IllegalStateException("deleteSpace in a read-only session (4.2)")
    checkWritable("deleteSpace")
    val order = db.spaceOrder(model)
    def body: Int =
      var deleted = 0
      for step <- order.emptying do
        val c    = db.dialect.countedDml(step.sql, Vector.empty)
        val rows = run(c.sql, Nil, deleteError, Some(space))
        if step.roots then deleted += (if c.isInstanceOf[CountingCompiled] then rows.size else rows.head.nn.toInt)
      wrote { w =>
        if !scope.space.contains(space) then w.anySpace()
        for m <- order.roots do { w.table(m.table); w.deleted(m.table) }
      }
      deleted
    if pinned == null then transaction(body) else body

  private[orm] def compilerOf(m: EntityMapping): QueryCompiler = db.compiler(m)
  private[orm] def rootRow(m: EntityMapping, alias: String): String = db.statements(m).rootRowAt(alias)
  private[orm] def mappingFor[T <: Root](using t: TypeToken[T]): EntityMapping = db.mappingOf(Reflection.of[T])

  /** Whether a row of `key`'s table names `id` in `key`'s column (1.1, WP22, G10): one `select 1 … limit 1` the ORM
    * writes, a key of `Database.referencesTo`. In a session of a tenant a tenant-scoped table is read through the
    * tenant's rows; a session without a tenant reads every tenant's, as a check before a delete across sites needs. A
    * space-scoped table is read through the session's space, or across those of the tenant in a session that reads every
    * space; a session with neither is refused, as with every statement of such a table (8.1.1).
    */
  def isReferenced(key: ForeignKey, id: UUID): Boolean =
    checkOpen("isReferenced")
    val m = db.mappingOf(key.root)
    val c = compilerOf(m).probe(key.table, key.column, key.tenantScoped && (scope.tenant.isDefined || m.spaceScoped), m.spaceScoped, id.toString)
    runQuery(c, "isReferenced").nonEmpty

  /** The database itself (7.3): the rows of a `sql"…"` statement, written in the dialect's SQL (Q-O16), as JSON
    * objects, one per row, keyed by column name. Its arguments are bound parameters, never spliced. Nothing comes into
    * the identity map.
    */
  def rows(f: Fragment): Vector[Json.Obj] =
    val text = fragmentText(f)
    checkScopedTables(text._1, Set.empty)
    runQuery(Compiled(db.dialect.rowsAsJson(text._1), text._2), "sql").map(r => Json.parse(r.nn).asInstanceOf[Json.Obj])

  /** `rows` with declared sources (D4, 8.1): in a session of a tenant each declared tenant-scoped table, and each table its
    * aggregate owns (every one has the tenant column, 8.1), is shadowed by a
    * common table expression of the same name that holds the tenant's rows only, `with "note" as (select * from "note"
    * where "tenant" = …) select * from (<the fragment>) q`, so that the fragment, its subqueries and its own `with`
    * read the tenant's rows. A tenant-scoped table the fragment names but does not declare is refused. A space-scoped
    * source is filtered by the session's space too (8.1.1), or by the tenant alone where the session reads every space;
    * a session with neither is refused it, declared or not.
    */
  def rows(d: DeclaredSql): Vector[Json.Obj] =
    val (text, params) = declaredText(d)
    runQuery(Compiled(db.dialect.rowsAsJson(text), params), "sql").map(r => Json.parse(r.nn).asInstanceOf[Json.Obj])

  /** The text `rows(d)` sends before `rowsAsJson` and the tenant token's binding, and its parameters. The tenant's
    * common table expressions are pure filters: the dialect may have them inlined (`Dialect.filterCte`), so that a
    * fragment that names a table twice (a self-join, a correlated `not exists`) still uses the table's indexes.
    */
  private[orm] def declaredText(d: DeclaredSql): (String, Vector[String | Null]) =
    val (sql, params) = fragmentText(d.fragment)
    val sources       = d.sources.map(t => db.mappingOf(Reflection.of(using t.asInstanceOf[TypeToken[Any]])))
    val spaced        = sources.filter(_.spaceScoped).flatMap(db.aggregateTables).toSet
    val tenantTables  = sources.filter(_.tenantScoped).flatMap(db.aggregateTables).distinct
    checkScopedTables(sql, tenantTables.toSet)
    if scope.space.isEmpty && !scope.everySpace then
      spaced.headOption.foreach(t => throw new IllegalStateException(withoutSpace(t)))
    val text =
      if tenantTables.isEmpty || scope.tenant.isEmpty then sql
      else
        val tc   = Mapping.quote(Statements.TenantColumn)
        val as   = db.dialect.filterCte
        val ctes = tenantTables.map { t =>
          val q     = Mapping.quote(t)
          val space = if spaced(t) then s" and ${Statements.inSpace(q)}" else ""
          s"$q $as (select * from ${db.dialect.tableBehindCte(t)} where $tc = ${Statements.Tenant}$space)"
        }
        s"with ${ctes.mkString(", ")} select * from ($sql) q"
    (text, params)

  /** A statement of the application's own that changes rows (1.1, WP15, D-S5; native DML): one `insert`, `update` or
    * `delete` of a `sql"…"` fragment in the dialect's SQL, without a `returning` of its own; answers how many rows it
    * changed. Its arguments are bound parameters. It bypasses the aggregates: no version is raised unless it raises
    * one, no snapshot or instance this session holds is touched, no observer hears of it. In a session of a tenant a
    * tenant-scoped table is refused, as for `rows` without declared sources; a space-scoped one in every session
    * (8.1.1). Not in a read-only session or transaction.
    */
  def execute(f: Fragment): Int =
    checkOpen("execute")
    if readOnly then throw new IllegalStateException("execute in a read-only session (4.2)")
    checkWritable("execute")
    val (sql, params) = fragmentText(f)
    checkScopedTables(sql, Set.empty)
    val c = db.dialect.countedDml(sql, params)
    val changed = queryCount(c).toInt
    wrote(_.statement(sql))
    changed

  private def fragmentText(f: Fragment): (String, Vector[String | Null]) =
    val b      = new StringBuilder
    val params = Vector.newBuilder[String | Null]
    f.parts.zipWithIndex.foreach { (part, i) =>
      if i > 0 then { params += Fragment.text(f.args(i - 1)); b.append(db.dialect.placeholder(i)) }
      b.append(part)
    }
    (b.toString, params.result())

  private def withoutSpace(table: String): String =
    s"sql\"…\" names the space-scoped table $table in a session without a space (8.1.1): SessionScope(tenant = …, space = …); " +
      "SessionScope.everySpace(…) reads across them"

  /** In a session of a tenant, a fragment that names a tenant-scoped table it has not declared is refused (D4, 8.1): its
    * rows would be every tenant's. One that names a space-scoped table is refused in every session (8.1.1).
    */
  private def checkScopedTables(sql: String, declared: Set[String]): Unit =
    val spaced = db.spaceTables
    if spaced.nonEmpty then
      Session.named(sql).find(n => spaced.contains(n) && !declared.contains(n)).foreach { t =>
        if scope.space.isEmpty && !scope.everySpace then throw new IllegalStateException(withoutSpace(t))
        throw new IllegalArgumentException(s"sql\"…\" names the space-scoped table $t; declare its root type with .from[…] (D4, 8.1.1)")
      }
      // the common table expression that holds the session's rows stands for the bare name only
      Session.qualified(sql).find((_, n) => spaced.contains(n)).foreach { (schema, t) =>
        throw new IllegalArgumentException(s"sql\"…\" names the space-scoped table $t with its schema $schema, which would read every space; " +
          "leave the schema out (8.1.1)")
      }
    if scope.tenant.isDefined then
      val tenant = db.tenantTables
      if tenant.nonEmpty then
        Session.named(sql).find(n => tenant.contains(n) && !declared.contains(n)).foreach { t =>
          throw new IllegalArgumentException(
            s"sql\"…\" names the tenant-scoped table $t in a session of a tenant; declare its root type with .from[…] (D4, 8.1)")
        }

  private[orm] def queryPairs(a: EntityMapping, b: EntityMapping, c: Compiled): Vector[(Root, Root)] =
    runQuery(c, s"query ${a.descriptor.name} join ${b.descriptor.name}").map { r =>
      val v = rowReader.elements(r.nn)
      (hydrateRoot(a, v(0).asInstanceOf[Json.Arr].elements), hydrateRoot(b, v(1).asInstanceOf[Json.Arr].elements))
    }

  private def runQuery(c: Compiled, what: => String): Vector[String | Null] =
    checkOpen(what)
    checkMayWait(what)
    run(c.sql, c.params.asInstanceOf[Seq[String]])

  private[orm] def queryRoots(m: EntityMapping, c: Compiled): Vector[Root] =
    runQuery(c, s"query ${m.descriptor.name}").map(r => hydrateRoot(m, rowReader.elements(r.nn)))

  private[orm] def queryPage(m: EntityMapping, c: Compiled): Vector[(Root, Vector[Json])] =
    runQuery(c, s"page ${m.descriptor.name}").map { r =>
      val v = rowReader.elements(r.nn)
      (hydrateRoot(m, v(0).asInstanceOf[Json.Arr].elements), v(1).asInstanceOf[Json.Arr].elements)
    }

  private[orm] def queryCount(c: Compiled): Long =
    val rows = runQuery(c, "count")
    if c.isInstanceOf[CountingCompiled] then rows.size.toLong else rows.head.nn.toLong

  private[orm] def queryRows(c: Compiled): Vector[Vector[Json]] =
    runQuery(c, "select").map(r => rowReader.elements(r.nn))

  private[orm] def queryValues(m: EntityMapping, c: Compiled): Vector[Any] =
    valueRows(m, queryRows(c))

  private[orm] def queryValuePairs(a: EntityMapping, b: EntityMapping, c: Compiled): Vector[(Any, Any)] =
    val rows = queryRows(c)
    val as = rows.map(_(0).asInstanceOf[Json.Arr].elements)
    val bs = rows.map(_(1).asInstanceOf[Json.Arr].elements)
    val left = if a.immutable then valueRows(a, as) else as.map(hydrateRoot(a, _))
    val right = if b.immutable then valueRows(b, bs) else bs.map(hydrateRoot(b, _))
    left.zip(right)

  private def valueById(m: EntityMapping, id: UUID): Any =
    val p = Pred.Cmp(Expr.Key[UUID](0), "=", Expr.Value(id))
    val c = compilerOf(m).roots(rootRow(m, "r"), Vector(p), Vector.empty, Some(1), None)
    queryValues(m, c).headOption.getOrElse(throw new NotFound(m.descriptor.name, id))

  /** Read an immutable aggregate through the same row codecs and batched collection statements as property roots.
    * All constructor arguments are present before a case class is instantiated, including its owned vectors.
    * Deferred owned vectors (`Deferred[Vector[Child]]`) stay unloaded until their `.get` is called.
    */
  private def valueRows(m: EntityMapping, rows: Vector[Vector[Json]]): Vector[Any] =
    if rows.isEmpty then Vector.empty
    else
      val rowM = m.base
      def idOfRow(mapping: EntityMapping, row: Vector[Json]): UUID =
        mapping.base.id.codec.decode(row.head, binder).asInstanceOf[UUID]
      def build(mapping: EntityMapping, data: Vector[Vector[Json]], contexts: Map[UUID, (UUID, Long)]): Vector[Any] =
        if data.isEmpty then return Vector.empty
        val baseMapping = mapping.base
        val eagerOwned = mapping.collections.filterNot(_.deferred).map { collection =>
          val ids = data.map(idOfRow(baseMapping, _)).distinct
          val rm = baseMapping.rootMapping
          val roots = ids.map(id => contexts(id)._1).distinct
          val raw = runFor(rm.table, roots, db.statements(rm).loadCollection(collection), Seq(uuidArray(ids)))
          val grouped = mutable.LinkedHashMap.empty[UUID, mutable.ArrayBuffer[Vector[Json]]]
          for row <- raw do
            val values = rowReader.elements(row.nn)
            val owner = idOfRow(baseMapping, values)
            val (root, version) = contexts(owner)
            val actual = rm.version.get.codec.decode(values(1), binder).asInstanceOf[Long]
            if actual != version then throw new StaleAggregate(rm.descriptor.name, root, version, s"the root is at version $actual; ${collection.path} would mix two states")
            val elements = grouped.getOrElseUpdate(owner, mutable.ArrayBuffer.empty)
            if values(2) != Json.Null then elements += values(2).asInstanceOf[Json.Arr].elements
          ids.foreach { id =>
            if !grouped.contains(id) then
              val (root, version) = contexts(id)
              throw new StaleAggregate(rm.descriptor.name, root, version, s"the owner of ${collection.path} was deleted")
          }
          val child = collection.element
          val childRows = grouped.valuesIterator.flatMap(_.iterator).toVector
          val childContexts = grouped.iterator.flatMap((id, es) => es.iterator.map(row => idOfRow(child, row) -> contexts(id))).toMap
          val children = build(child, childRows, childContexts)
          val byId = childRows.zip(children).map((row, value) => idOfRow(child, row) -> value).toMap
          collection.name -> grouped.iterator.map((id, es) => id -> es.toVector.map(row => byId(idOfRow(child, row)))).toMap
        }.toMap
        val deferredCols = mapping.collections.filter(_.deferred)
        data.map { row =>
          val id = idOfRow(baseMapping, row)
          val am = classOf(baseMapping, row)
          val pos = am.rowPositions
          val columns = am.columns.zipWithIndex.map((c, idx) => c.name -> c.codec.decode(row(pos(idx)), binder)).toMap
          val (rootId, rootVersion) = contexts(id)
          val lazyOwned = deferredCols.map { collection =>
            val what = s"${collection.path} of $id"
            collection.name -> Deferred.stored[Vector[Any]](what, () => loadDeferredValueCollection(baseMapping, collection, id, rootId, rootVersion, build))
          }.toMap
          val collections: Map[String, Any] = eagerOwned.map((name, values) => name -> values(id)) ++ lazyOwned
          am.shape.instantiate(columns, collections)
        }
      val contexts = rows.map { row =>
        val id = idOfRow(rowM, row)
        id -> (id, rowM.version.get.codec.decode(row(1), binder).asInstanceOf[Long])
      }.toMap
      val values = build(m, rows, contexts).filter(m.accepts)
      rows.foreach(row => noteSpace(rowM, idOfRow(rowM, row), row))
      if !readOnly then values.foreach { value =>
        val am = actual(rowM, value)
        val snapshot = ValueSnapshot.capture(am, value)
        rememberValue((rowM.table, snapshot.id), Some(snapshot))
      }
      values

  private def loadDeferredValueCollection(
      ownerMapping: EntityMapping,
      collection: CollectionMapping,
      ownerId: UUID,
      rootId: UUID,
      expectedVersion: Long,
      build: (EntityMapping, Vector[Vector[Json]], Map[UUID, (UUID, Long)]) => Vector[Any]
  ): Vector[Any] =
    val what = s"${collection.path} of $ownerId"
    checkOpen(what)
    checkMayWait(what)
    val rm = ownerMapping.rootMapping
    val raw = runFor(rm.table, Seq(rootId), db.statements(rm).loadCollection(collection), Seq(uuidArray(Seq(ownerId))))
    var found = false
    val elementRows = Vector.newBuilder[Vector[Json]]
    for row <- raw do
      val values = rowReader.elements(row.nn)
      val id = ownerMapping.id.codec.decode(values(0), binder).asInstanceOf[UUID]
      if id == ownerId then
        found = true
        val actualVersion = rm.version.get.codec.decode(values(1), binder).asInstanceOf[Long]
        if actualVersion != expectedVersion && !readOnly then
          throw new StaleAggregate(rm.descriptor.name, rootId, expectedVersion, s"the root is at version $actualVersion; ${collection.path} would mix two states")
        if values(2) != Json.Null then elementRows += values(2).asInstanceOf[Json.Arr].elements
    if !found then
      if readOnly then Vector.empty
      else throw new StaleAggregate(rm.descriptor.name, rootId, expectedVersion, s"the owner of ${collection.path} was deleted")
    else
      val rows = elementRows.result()
      val child = collection.element
      val childContexts = rows.map(r => child.base.id.codec.decode(r.head, binder).asInstanceOf[UUID] -> (rootId, expectedVersion)).toMap
      build(child, rows, childContexts)

  /** Batch-loads target aggregates for the requested reference paths in one statement per target table and returns
    * copies of `values` with their `Ref` fields in the `isLoaded` state.
    */
  private[orm] def prefetchReferences(m: EntityMapping, values: Vector[Any], fetches: Vector[Vector[String]]): Vector[Any] =
    if values.isEmpty || fetches.isEmpty then values
    else
      fetches.distinct.foldLeft(values) { (current, path) =>
        val memberPath = path.mkString(".")
        val col = m.columns.find(_.name == memberPath).getOrElse(
          throw new MappingException(s"${m.descriptor.name} has no column $memberPath")
        )
        val (refCodec, optionalRef) = col.codec match
          case r: Codec.Reference => (r, false)
          case o: Codec.Optional =>
            o.inner match
              case r: Codec.Reference => (r, true)
              case _ => throw new MappingException(s"${m.descriptor.name}.$memberPath is not a Ref column")
          case _ => throw new MappingException(s"${m.descriptor.name}.$memberPath is not a Ref column")
        val targetMapping = db.mappingOf(Reflection.registry.bySymbol(refCodec.target).get)
        val ids = current.flatMap { v =>
          col.value(v) match
            case r: Ref[?] => r.id
            case Some(r: Ref[?]) => r.id
            case _ => None
        }.distinct
        if ids.isEmpty then current
        else
          val byId: Map[UUID, Any] =
            if targetMapping.immutable then
              val raw = runFor(targetMapping.base.table, ids, db.statements(targetMapping.base).loadRoots, Seq(uuidArray(ids)))
              val loaded = valueRows(targetMapping, raw.map(r => rowReader.elements(r.nn)))
              loaded.map(x => actual(targetMapping.base, x).idOf(x) -> x).toMap
            else findAll(targetMapping.descriptor, ids)
          val steps = col.via :+ col.property.asInstanceOf[com.anjunar.scalaee.property.resolution.LogicalProperty.Plain[Any]]
          def replaceRef(owner: Any, idx: Int): Any =
            val prop = steps(idx)
            val updatedVal =
              if idx < steps.size - 1 then replaceRef(prop.get(owner), idx + 1)
              else if optionalRef then
                prop.get(owner).asInstanceOf[Option[Ref[Any]]].map {
                  case r if r.id.exists(byId.contains) => Ref.loaded[Any](r.id.get, byId(r.id.get))
                  case r => r
                }
              else
                prop.get(owner).asInstanceOf[Ref[Any]] match
                  case r if r.id.exists(byId.contains) => Ref.loaded[Any](r.id.get, byId(r.id.get))
                  case r => r
            prop.member.updatedAny(owner, updatedVal)
          current.map { v =>
            val vm = actual(m.base, v)
            if vm.ownsColumn(col.column) then replaceRef(v, 0) else v
          }
      }

  private[orm] def decode(j: Json, codec: Option[Codec]): Any = codec match
    case Some(c) => if j == Json.Null && !c.nullable then null else c.decode(j, binder)
    case None    => j

  private def valueMapping[T](using token: TypeToken[T]): EntityMapping =
    val m = db.mappingOf(Reflection.of[T])
    if !m.immutable || !m.isRoot then throw new MappingException(s"${m.descriptor.name}: requires a case-class table root")
    m

  /** Save a constructor value through the same aggregate statements and version guard as a classic root. */
  def saveValue[T](value: T)(using token: TypeToken[T]): T =
    checkOpen("saveValue")
    if readOnly then throw new IllegalStateException("saveValue in a read-only session")
    checkWritable("saveValue")
    checkMayWait("saveValue")
    val declaredM = valueMapping[T]
    val baseM = declaredM.base
    val m = actual(baseM, value)
    val snapshot = ValueSnapshot.capture(m, value, validate = true)
    val expected = snapshot.version.get
    val key = (baseM.table, snapshot.id)
    val validations = (baseM.definition.toVector ++ (if m eq baseM then Vector.empty else m.definition.toVector)).flatMap(_.validate(value))
    if validations.nonEmpty then throw new ValidationFailed(m.descriptor.name, snapshot.id, validations)
    def stale(): StaleAggregate = new StaleAggregate(m.descriptor.name, snapshot.id, expected, "another writer saved it, or it was deleted")
    if expected < -1L then throw IllegalArgumentException("a version must be -1 for a new value or nonnegative")
    val before = if expected == -1L then None else
      val original = valueSnapshots.getOrElse(key, {
        try
          val existing = valueById(baseM, snapshot.id)
          ValueSnapshot.capture(actual(baseM, existing), existing)
        catch case _: NotFound => throw stale()
      })
      if !original.version.contains(expected) then throw stale()
      if original.discriminator != snapshot.discriminator then
        throw new MappingException(s"${m.descriptor.name}: a stored aggregate cannot change its discriminator")
      Some(original)
    val statements = db.statements(baseM)
    val diff = new ValueDiff(statements, before, snapshot)
    if diff.isEmpty then value
    else
      val params = diff.parameters
      val steps = if diff.inserting then statements.insertSteps else statements.updateSteps
      def writeError(f: SqlFailure): Throwable = db.dialect.failure(f) match
        case FailureKind.AssertionFailed => new AggregateDamaged(m.descriptor.name, Some(snapshot.id), f)
        case _ => defaultError(f)
      val rows = if steps.nonEmpty then executeAggregateSteps(baseM, Vector(snapshot.id -> expected), steps, params, writeError)
      else
        val sql = if diff.inserting then statements.insert else statements.update
        val answer = run(sql, params, writeError)
        answer.headOption.filter(_ != null).toVector.flatMap(r => rowReader.elements(r.nn).map(_.asInstanceOf[Json.Arr].elements))
      val row = rows.headOption.getOrElse(throw stale())
      val version = m.version.get.codec.decode(row(1), binder).asInstanceOf[Long]
      val columns = m.columns.map { c =>
        val colVal =
          if c == m.version.get then version
          else if c.deferred then
            // Re-bind written Deferred.of(...) values to a stored lazy reader for future saves
            c.codec match
              case dc: Codec.DeferredColumn => binder.deferred(dc, snapshot.id)
              case opt: Codec.Optional =>
                c.value(value).asInstanceOf[Option[Any]].map(_ => binder.deferred(Codec.deferredOf(opt).get, snapshot.id))
              case _ => c.value(value)
          else c.value(value)
        c.name -> colVal
      }.toMap
      val owned: Map[String, Any] = m.collections.map { c =>
        if c.deferred then
          val raw = c.property.asInstanceOf[com.anjunar.scalaee.property.resolution.LogicalProperty.Plain[Any]].get(value)
          c.name -> raw
        else c.name -> c.elements(value)
      }.toMap
      val saved = m.shape.instantiate(columns, owned).asInstanceOf[T]
      rememberValue(key, Some(ValueSnapshot.capture(m, saved)))
      wrote(_.aggregate(baseM.table, snapshot.id))
      saved

  def deleteValue[T](value: T)(using TypeToken[T]): Unit =
    checkOpen("deleteValue")
    if readOnly then throw new IllegalStateException("deleteValue in a read-only session")
    checkWritable("deleteValue")
    checkMayWait("deleteValue")
    val declaredM = valueMapping[T]
    val baseM = declaredM.base
    val m = actual(baseM, value)
    val id = m.idOf(value)
    val expected = m.version.get.value(value).asInstanceOf[Long]
    val rows = run(db.statements(baseM).delete, Seq(id.toString, expected.toString), deleteError)
    if rows.isEmpty then throw new StaleAggregate(m.descriptor.name, id, expected, "another writer saved it, or it was deleted")
    rememberValue((baseM.table, id), None)
    wrote { w => w.aggregate(baseM.table, id); w.deleted(baseM.table) }

  private def rememberValue(key: (String, UUID), snapshot: Option[ValueSnapshot]): Unit =
    val before = valueSnapshots.get(key)
    def set(value: Option[ValueSnapshot]): Unit = value match
      case Some(v) => valueSnapshots(key) = v
      case None => valueSnapshots.remove(key)
    set(snapshot)
    if pinned != null then provisional += (() => set(before))

  // ---- saving (4.3, 5.2) -------------------------------------------------------------------------------------------

  private def obj(fields: Iterable[(String, Json)]): Json = new Json.Obj(fields.toVector)

  // ---- the exact-locale editor (WP2) ------------------------------------------------------------------------------------

  private val editors = new java.util.IdentityHashMap[Entity, Translations[?]]()

  /** The locale this session reads and writes localized members in: its scope's, else the database's first (8.2). */
  def activeLocale: String = scope.locale.orElse(db.locales.headOption).getOrElse(throw new IllegalStateException(
    "a localized member needs the session's locale or the database's locales (8.2)"))

  /** The exact-locale editor of `entity`'s localized members (WP2): every language, not only the session's; written by
    * the next save of its aggregate, in the same statement. One per entity in this session.
    */
  def translations[E <: Entity](entity: E): Translations[E] =
    checkOpen("translations")
    editors.get(entity) match
      case null =>
        val t = new Translations[E](this, entity, mappingOf(entity), snapshotOf(entity) != null)
        editors.put(entity, t)
        t
      case t => t.asInstanceOf[Translations[E]]

  /** Every stored language of `entity`'s localized `columns`, by member name (one statement). */
  private[orm] def storedTranslations(m: EntityMapping, entity: Entity, columns: Vector[ColumnMapping]): Map[String, Map[String, Json]] =
    if columns.isEmpty then Map.empty
    else
      readRow(m, entity.id.get, columns.map(c => s"${c.quoted} as ${Mapping.quote(c.name)}").mkString(", "), "translations") match
        case None => Map.empty
        case Some(row) =>
          val fields = Json.parse(row.nn).asInstanceOf[Json.Obj].fields.toMap
          columns.map { c =>
            val map = fields.getOrElse(c.name, Json.Null) match
              case o: Json.Obj => o.fields.toMap
              case Json.Str(s) => Json.parse(s) match // SQLite keeps JSON as text
                case o: Json.Obj => o.fields.toMap
                case _           => Map.empty[String, Json]
              case _ => Map.empty[String, Json]
            c.name -> map
          }.toMap


  /** Whether `entity`'s column `c` differs from what it was loaded or last saved with (a new entity: always; one loaded
    * read-only: never, it keeps no columns to compare with and no save writes it).
    */
  private[orm] def memberChanged(c: ColumnMapping, entity: Entity): Boolean =
    snapshotOf(entity) match
      case null => true
      case snap => !snap.nn.readOnly && !snap.nn.columns.same(c, entity)

  /** The columns an insert or update sends: every one, the same JSON shape each time (a G3 comparison found a save
    * with only the changed columns slower, WP12b report), except a deferred column the save does not write, which is
    * never read to be sent unused.
    */
  private def sent(cols: Vector[ColumnMapping], written: ColumnMapping => Boolean): Vector[ColumnMapping] =
    if cols.exists(c => c.deferred) then cols.filter(c => !c.deferred || written(c)) else cols

  /** What the save writes for `col` of `x`: a localized column with the editor's edits as every language's values. */
  private def written(col: ColumnMapping, x: Any): Json =
    if col.localized && !editors.isEmpty then
      editors.get(x.asInstanceOf[AnyRef]) match
        case null => col.read(x)
        case t    => if t.dirty(col) then t.written(col) else col.read(x)
    else col.read(x)

  /** Whether the editor changed `col` of `x` since the last save. */
  private def edited(col: ColumnMapping, x: Any): Boolean =
    col.localized && !editors.isEmpty && (editors.get(x.asInstanceOf[AnyRef]) match
      case null => false
      case t    => t.dirty(col))

  /** The diff of one write statement over all its roots: per collection of the aggregate's tree the deleted, updated
    * and inserted rows, and the snapshots every touched entity gets if the statement succeeds.
    */
  private final class Diff(val statements: AggregateStatements):
    private val n = statements.tree.size
    val del       = Array.fill(n)(mutable.ArrayBuffer.empty[Json])
    val upd       = Array.fill(n)(mutable.ArrayBuffer.empty[Json])
    val ins       = Array.fill(n)(mutable.ArrayBuffer.empty[Json])
    val delIds    = Array.fill(n)(mutable.HashSet.empty[UUID])
    val insIds    = Array.fill(n)(mutable.HashSet.empty[UUID])
    /** The inserted elements per collection, in `ins` order: their `@Generated` values are read back (1.1, WP3). */
    val insElements = Array.fill(n)(mutable.ArrayBuffer.empty[Entity])
    val after     = mutable.ArrayBuffer.empty[(Entity, EntitySnapshot | Null, EntitySnapshot)]
    /** What the save does, for its caller and the observers (4.3, 8.4). */
    val changes   = mutable.ArrayBuffer.empty[EntityChange]
    /** Per many-to-many member of the aggregate (WP11) the removed, the changed (a list's positions, WP11b) and the
      * added links, `{"o": owner, "t": target}` and a list's `"p": position`.
      */
    val linkDel   = Array.fill(statements.links.size)(mutable.ArrayBuffer.empty[Json])
    val linkUpd   = Array.fill(statements.links.size)(mutable.ArrayBuffer.empty[Json])
    val linkIns   = Array.fill(statements.links.size)(mutable.ArrayBuffer.empty[Json])
    def rows: Int = del.map(_.size).sum + upd.map(_.size).sum + ins.map(_.size).sum + linkDel.map(_.size).sum +
      linkUpd.map(_.size).sum + linkIns.map(_.size).sum
    def linkIndex(l: LinkMapping): Int = statements.links.indexWhere(_ eq l)

    /** Adds `props` to the update this diff records for `id`, or records one (WP11: a member's links beside its columns). */
    def mergeUpdate(m: EntityMapping, id: UUID, path: String, root: Root, entity: Entity, props: Vector[PropertyChange]): Unit =
      val at = changes.lastIndexWhere(ch => ch.kind == ChangeKind.Updated && ch.id == id)
      if at >= 0 then changes(at) = changes(at).copy(properties = changes(at).properties ++ props)
      else record(ChangeKind.Updated, m, id, path, root, Some(entity), props)
    def index(c: CollectionMapping): Int = statements.tree.indexWhere(_ eq c)

    /** Undo what a root contributed that turned out unchanged (nothing but snapshots). */
    def truncate(to: Int): Unit = after.dropRightInPlace(after.size - to)

    def record(kind: ChangeKind, m: EntityMapping, id: UUID, path: String, root: Root, entity: Option[Entity],
               props: Vector[PropertyChange]): Unit =
      changes += EntityChange(kind, m.descriptor.name, id, path, root, entity, props)

    /** Elements that exist and entered another owner (1.1, WP6, 14.3): matched with their deletes by [[resolveMoves]]. */
    val moves = mutable.ArrayBuffer.empty[Move]

    /** Each move becomes an update of the row's parent column (and position, and changed columns) instead of a delete
      * and an insert, which would cascade to what the element owns; an element that entered an owner but left none in
      * this save belongs to another aggregate, and is refused as before (3.1 rule 2).
      */
    def resolveMoves(): Unit =
      for mv <- moves do
        val k = mv.k
        val c = mv.c
        if !delIds(k).contains(mv.id) then
          throw new IllegalArgumentException(s"${c.path}: ${mv.id} belongs to another owner outside this save; " +
            "an owned entity moves within its aggregate, else a move is a delete and an insert with a new id (3.1 rule 2, 14.3)")
        val gone = changes.indexWhere(ch => ch.kind == ChangeKind.Deleted && ch.id == mv.id)
        if gone < 0 || !(changes(gone).root eq mv.root) then
          throw new IllegalArgumentException(s"${c.path}: ${mv.id} moves to another aggregate; an owned entity moves within its aggregate, " +
            "else a move is a delete and an insert with a new id (3.1 rule 2, 14.3)")
        val at   = del(k).indexWhere(j => field(j, c.element.id.column) == mv.id.toString)
        val from = field(del(k)(at), "__owner")
        for p <- c.owner.parent do
          if delIds(index(p)).contains(UUID.fromString(from)) then
            throw new IllegalArgumentException(s"${c.path}: ${mv.id} moves out of an owner this save deletes; save the move first (14.3)")
        del(k).remove(at)
        delIds(k) -= mv.id
        changes.remove(changes.indexWhere(ch => ch.kind == ChangeKind.Deleted && ch.id == mv.id))
        val mask = mv.changed.map(_.column) ++ (if c.ordered then Seq("position") else Nil)
        upd(k) += elementJson(c, mv.owner, mv.entity, mv.position, Some(mask), Some(from))
        record(ChangeKind.Updated, mv.mapping, mv.id, c.path, mv.root, Some(mv.entity),
          mv.changed.map(col => PropertyChange(col.name, snapshotOf(mv.entity).nn.columns.json(col), col.read(mv.entity))) :+
            PropertyChange(c.ownerColumn, Json.Str(from), Json.Str(mv.owner.toString)))

    private def field(j: Json, name: String): String = j match
      case o: Json.Obj => o.fields.collectFirst { case (`name`, Json.Str(s)) => s }.getOrElse("")
      case _           => ""

    /** 3.1 rule 2: an owned entity does not move between owners; a set or list holds it once. */
    def checkMoves(): Unit =
      for k <- 0 until n do
        val both = delIds(k).intersect(insIds(k))
        if both.nonEmpty then
          throw new IllegalArgumentException(s"${statements.tree(k).path}: ${both.head} moves between owners; " +
            "an owned entity has one owner, a move is a delete and an insert with a new id (3.1 rule 2)")

  /** An element that exists and entered `owner`'s collection `c` at `position` (WP6). */
  private final class Move(val k: Int, val c: CollectionMapping, val mapping: EntityMapping, val entity: Entity, val id: UUID,
                           val owner: UUID, val position: Int, val changed: Vector[ColumnMapping], val root: Root)

  /** An element with a snapshot entering `c` of `owner`: a move (WP6), resolved at the end of the diff; what it owns is
    * diffed against its snapshot, as where it was.
    */
  private def moveIn(c: CollectionMapping, k: Int, ea: EntityMapping, ye: Entity, yid: UUID, owner: UUID, i: Int, root: Root,
                     diff: Diff): Unit =
    val ys = snapshotOf(ye).nn
    if ys.readOnly then throw new IllegalStateException(s"${c.path}: $yid was loaded read-only (4.2); save refuses it")
    diff.moves += new Move(k, c, ea, ye, yid, owner, i, ea.written.filter(col => !ys.columns.same(col, ye) || edited(col, ye)), root)
    val sub = diffBelow(ea, ye, ys, root, diff, c.path)
    diff.after += ((ye, ys, new EntitySnapshot(columnsOf(ea, ye), sub)))

  private def elementJson(c: CollectionMapping, owner: UUID, x: Any, position: Int, mask: Option[Iterable[String]],
                          from: Option[String] = None): Json =
    val e = actual(c.element, x)
    obj(Seq(e.id.column -> e.id.read(x), "__owner" -> Json.Str(owner.toString)) ++ from.map(f => "__from" -> Json.Str(f)).toSeq ++
      (if c.ordered then Seq("position" -> Json.Num(position)) else Nil) ++
      mask.map(m => "m" -> obj(m.map(_ -> Json.True))).toSeq ++
      discriminated(e) ++ sent(e.written, mask.fold((_: ColumnMapping) => true)(m => (col: ColumnMapping) => m.exists(_ == col.column))).map(col => col.column -> written(col, x)))

  private def loadedState(c: CollectionMapping, root: Root, xs: Vector[Any]): CollectionState =
    val st = new CollectionState(c, this, root)
    st.loaded = true
    st.elements = elementSnapshots(c.element, xs)
    st

  private def linkJson(owner: UUID, target: UUID): Json =
    obj(Seq("o" -> Json.Str(owner.toString), "t" -> Json.Str(target.toString)))

  /** A list's link at `position` (WP11b). */
  private def linkJson(owner: UUID, target: UUID, position: Int): Json =
    obj(Seq("o" -> Json.Str(owner.toString), "t" -> Json.Str(target.toString), "p" -> Json.Num(position)))

  private def idsJson(ids: Vector[UUID]): Json = Json.Arr(ids.map(i => Json.Str(i.toString)))

  private def loadedLink(l: LinkMapping, root: Root, ids: Vector[UUID]): LinkState =
    val st = new LinkState(l, this, root)
    st.loaded = true
    st.ids = ids
    st

  /** The links of an entity new to the database (WP11): every one inserted. */
  private def insertLinks(m: EntityMapping, x: Entity, root: Root, states: CollectionStates, diff: Diff): Unit =
    val id = m.idOf(x)
    for l <- m.links do
      val ids = l.ids(x)
      val j   = diff.linkIndex(l)
      if l.ordered then for (t, p) <- ids.zipWithIndex do diff.linkIns(j) += linkJson(id, t, p)
      else for t <- ids do diff.linkIns(j) += linkJson(id, t)
      states.setLink(l.name, loadedLink(l, root, ids))

  /** The links of an entity that exists, against its snapshot (WP11): a member not loaded is not written (a write
    * loads it first). Answers the members that changed, their ids before and after.
    */
  private def diffLinks(m: EntityMapping, x: Entity, snap: EntitySnapshot, root: Root, states: CollectionStates,
                        diff: Diff): Vector[PropertyChange] =
    val id = m.idOf(x)
    m.links.flatMap { l =>
      snap.collections.link(l.name) match
        case Some(st) if st.loaded && l.ordered =>
          // a list (WP11b): per position the target now against the one before
          val now = l.ids(x)
          val was = st.ids
          val j   = diff.linkIndex(l)
          for p <- 0 until math.max(now.size, was.size) do
            if p >= now.size then diff.linkDel(j) += linkJson(id, was(p), p)
            else if p >= was.size then diff.linkIns(j) += linkJson(id, now(p), p)
            else if now(p) != was(p) then diff.linkUpd(j) += linkJson(id, now(p), p)
          states.setLink(l.name, loadedLink(l, root, now))
          if now == was then None else Some(PropertyChange(l.name, idsJson(was), idsJson(now)))
        case Some(st) if st.loaded =>
          val now    = l.ids(x)
          val before = st.ids.toSet
          val after  = now.toSet
          val j      = diff.linkIndex(l)
          for t <- st.ids if !after.contains(t) do diff.linkDel(j) += linkJson(id, t)
          for t <- now if !before.contains(t) do diff.linkIns(j) += linkJson(id, t)
          states.setLink(l.name, loadedLink(l, root, now))
          if before == after then None else Some(PropertyChange(l.name, idsJson(st.ids), idsJson(now)))
        case Some(st) =>
          states.setLink(l.name, st)
          None
        case None => None
    }

  /** The collections of an entity that is new to the database, at every level: all their elements are inserted. */
  private def insertBelow(m: EntityMapping, x: Entity, root: Root, diff: Diff): CollectionStates =
    val states = new CollectionStates
    val id     = m.idOf(x)
    for c <- m.collections do
      val k  = diff.index(c)
      val xs = c.elements(x)
      for (y, i) <- xs.zipWithIndex do
        val e   = actual(c.element, y)
        val yid = e.idOf(y)
        val ye  = y.asInstanceOf[Entity]
        if snapshotOf(ye) != null then moveIn(c, k, e, ye, yid, id, i, root, diff)
        else
          if !diff.insIds(k).add(yid) then
            throw new IllegalArgumentException(s"${c.path}: $yid is held twice; an owned entity has one owner (3.1 rule 2)")
          diff.ins(k) += elementJson(c, id, y, i, None)
          diff.insElements(k) += ye
          diff.record(ChangeKind.Inserted, e, yid, c.path, root, Some(ye), inserted(e, y))
          val sub = insertBelow(e, ye, root, diff)
          diff.after += ((ye, snapshotOf(ye), new EntitySnapshot(columnsOf(e, ye), sub)))

      states(c.name) = loadedState(c, root, xs)
    insertLinks(m, x, root, states, diff)
    states

  /** The diff of an entity that exists, against its snapshot, at every level below it (4.3 step 2). */
  private def diffBelow(m: EntityMapping, x: Entity, snap: EntitySnapshot, root: Root, diff: Diff, path: String): CollectionStates =
    val states = new CollectionStates
    val id     = m.idOf(x)
    for c <- m.collections do
      val st = snap.collections(c.name)
      if !st.loaded then
        states(c.name) = st // not loaded, so not written either (a write loads first): not part of the diff (4.3)
      else
        val k       = diff.index(c)
        val e       = c.element
        val before  = st.elements.map(s => s.id -> s).toMap
        val current = c.elements(x)
        val nowIds  = current.map(e.idOf).toSet
        if nowIds.size != current.size then
          throw new IllegalArgumentException(s"${c.path} of $id holds an element twice; an owned entity has one place (3.1)")
        for old <- st.elements if !nowIds.contains(old.id) do
          diff.del(k) += obj(Seq(e.id.column -> Json.Str(old.id.toString), "__owner" -> Json.Str(id.toString)))
          diff.delIds(k) += old.id
          diff.record(ChangeKind.Deleted, old.mapping, old.id, c.path, root, None,
            old.mapping.written.filter(old.columns.contains).map(col => PropertyChange(col.name, old.columns.json(col), Json.Null)))
        for (y, i) <- current.zipWithIndex do
          val ye  = y.asInstanceOf[Entity]
          val yid = e.idOf(y)
          val ea  = actual(e, y)
          before.get(yid) match
            case None if snapshotOf(ye) != null => moveIn(c, k, ea, ye, yid, id, i, root, diff)
            case None =>
              if !diff.insIds(k).add(yid) then
                throw new IllegalArgumentException(s"${c.path}: $yid is held twice; an owned entity has one owner (3.1 rule 2)")
              diff.ins(k) += elementJson(c, id, y, i, None)
              diff.insElements(k) += ye

              diff.record(ChangeKind.Inserted, ea, yid, c.path, root, Some(ye), inserted(ea, y))
              val sub = insertBelow(ea, ye, root, diff)
              diff.after += ((ye, snapshotOf(ye), new EntitySnapshot(columnsOf(ea, ye), sub)))
            case Some(old) =>
              val changedCols = ea.written.filter(col => !old.columns.same(col, y) || edited(col, y))
              val cols = changedCols.map(_.column)
              val moved = c.ordered && old.position != i
              val mask = if moved then cols :+ "position" else cols
              if mask.nonEmpty then
                diff.upd(k) += elementJson(c, id, y, i, Some(mask))
                diff.record(ChangeKind.Updated, ea, yid, c.path, root, Some(ye),
                  changedCols.map(col => PropertyChange(col.name, old.columns.json(col), col.read(y))) ++
                    (if moved then Vector(PropertyChange("position", Json.Num(old.position), Json.Num(i))) else Vector.empty))
              val ys = snapshotOf(ye)
              if ys == null then throw new IllegalStateException(s"${c.path}: $yid was loaded but has no snapshot")
              val sub = diffBelow(ea, ye, ys, root, diff, c.path)
              diff.after += ((ye, ys, new EntitySnapshot(columnsOf(ea, ye), sub)))
        states(c.name) = loadedState(c, root, current)
    val linked = diffLinks(m, x, snap, root, states, diff)
    if linked.nonEmpty then diff.mergeUpdate(m, id, path, root, x, linked)
    states

  /** What one root contributes to a write statement, and the collection states its snapshot gets if it succeeds. */
  private final class Planned(val root: Root, val before: EntitySnapshot | Null, val rootJson: Json,
                              val states: CollectionStates)

  private def inserted(m: EntityMapping, x: Any): Vector[PropertyChange] =
    m.written.map(c => PropertyChange(c.name, Json.Null, c.read(x))) ++
      m.links.map(l => PropertyChange(l.name, Json.Null, idsJson(l.ids(x))))

  private def planInsert(base: EntityMapping, root: Root, diff: Diff): Planned =
    val m = actual(base, root)
    if root.version.get != -1L then
      throw new IllegalStateException(s"${m.descriptor.name} ${root.id.get} has a version but no snapshot; 1.0 does not save it (Q-O3)")
    diff.record(ChangeKind.Inserted, m, root.id.get, m.descriptor.name, root, Some(root), inserted(m, root))
    val states = insertBelow(m, root, root, diff)
    new Planned(root, null, obj(Seq(m.id.column -> m.id.read(root)) ++ discriminated(m) ++ m.written.map(c => c.column -> written(c, root))), states)

  /** `None` when nothing changed (4.3 step 3). */
  private def planUpdate(base: EntityMapping, root: Root, snap: EntitySnapshot, diff: Diff): Option[Planned] =
    val m = actual(base, root)
    if snap.readOnly then
      throw new IllegalStateException(s"${m.descriptor.name} ${root.id.get} was loaded read-only (4.2); save refuses it")
    val (rows, after) = (diff.rows, diff.after.size)
    val changed  = m.written.filter(c => !snap.columns.same(c, root) || edited(c, root))
    val expected = root.version.get
    val first    = diff.changes.size
    val states   = diffBelow(m, root, snap, root, diff, m.descriptor.name)
    if changed.isEmpty && diff.rows == rows && expected == version(root) then
      diff.truncate(after)
      None
    else
      // the root first, then what it owns; its links' changes (WP11) join its columns'
      val own   = (first until diff.changes.size).find(i => diff.changes(i).kind == ChangeKind.Updated && diff.changes(i).id == root.id.get)
      val links = own.map(i => diff.changes.remove(i).properties).getOrElse(Vector.empty)
      val props = changed.map(c => PropertyChange(c.name, snap.columns.json(c), c.read(root))) ++ links
      if props.nonEmpty then
        diff.changes.insert(first, EntityChange(ChangeKind.Updated, m.descriptor.name, root.id.get, m.descriptor.name, root,
          Some(root), props))
      val rootJson = obj(Seq(m.id.column -> m.id.read(root), "expected" -> Json.Num(expected),
        "m" -> obj(changed.map(_.column -> Json.True))) ++ sent(m.written, changed.contains).map(c => c.column -> written(c, root)))
      Some(new Planned(root, snap, rootJson, states))

  /** Saves `root` (4.3): an insert for a new aggregate, else the diff against its snapshot at every level in one
    * statement with the version guard; nothing when nothing changed. Returns whether a statement ran.
    * `StaleAggregate` when the database is not at the expected version, `AggregateDamaged` when its rows are not what
    * the snapshot said (5.4).
    */
  def save[T <: Root](root: T): Boolean = write(Seq(root))._1 > 0

  /** `save`, answering what it wrote (4.3): the root and each owned entity inserted, changed or deleted, with the
    * properties that changed; empty when nothing changed.
    */
  def saveChanges[T <: Root](root: T): Vector[EntityChange] = write(Seq(root))._2

  /** Saves roots of one type (4.3): the new ones in one statement, the changed ones in another, each all or nothing
    * (5.4); both inside one transaction where there are both. Every root is validated first (8.3). Returns how many
    * roots were written.
    */
  def saveAll[T <: Root](roots: Seq[T]): Int = write(roots)._1

  /** `saveAll`, answering what it wrote (4.3). */
  def saveAllChanges[T <: Root](roots: Seq[T]): Vector[EntityChange] = write(roots)._2

  /** What `saveChanges(root)` would write now, without a statement (1.1, A-O14): the same diff against the snapshot,
    * so code that runs after a document was applied can ask what it changed before the save (the stack's
    * `val prior = request.status; change(); …` frames). An aggregate never saved answers its insert. Unlike a save it
    * neither validates nor checks owner pointers, and it changes nothing: the snapshot stays the state before. A
    * collection the diff must compare is loaded, as the save would load it.
    */
  def pendingChanges[T <: Root](root: T): Vector[EntityChange] =
    checkOpen("pendingChanges")
    refuseDetached(root, "pendingChanges")
    val m    = mappingOf(root).base
    val diff = new Diff(db.statements(m))
    snapshotOf(root) match
      case null => planInsert(m, root, diff)
      case snap => planUpdate(m, root, snap.nn, diff)
    diff.resolveMoves()
    diff.changes.toVector

  /** The value `property` of `entity` (a root or an owned entity this session read or wrote) held when it was last
    * read or written: the snapshot's, the state before a document was applied (1.1, A-O14). `None` for an entity
    * without a snapshot (new, or not this session's) or one a read-only session loaded, which keeps no columns. A
    * member that is no column (a collection, an owned to-one entity) is an `IllegalArgumentException`.
    *
    * A reference answers the snapshot's `Ref`, not its id (F-C4-4): its id is `.id`, an `Option[UUID]` that is empty for
    * a NULL foreign key, as in `session.loadedValue(user, PropertyPath[User](_.manager)).flatMap(_.id)`.
    */
  def loadedValue(entity: Entity, property: String): Option[Any] =
    val m   = actual(mappingOf(entity), entity)
    val col = m.columns.find(_.name == property).getOrElse(
      throw new IllegalArgumentException(s"${m.descriptor.name}.$property is not a column of the snapshot (a scalar, a reference or an embedded value)"))
    snapshotOf(entity) match
      case null                                       => None
      case snap if snap.nn.columns.contains(col)       => Some(snap.nn.columns.raw(col))
      case _                                          => None

  /** [[loadedValue]] by a path of one member: `session.loadedValue(order, PropertyPath[Order](_.status))`. */
  def loadedValue[E <: Entity, V](entity: E, path: PropertyPath[E, V]): Option[V] =
    path.steps match
      case Seq(PathStep.Member(name)) => loadedValue(entity, name).asInstanceOf[Option[V]]
      case _ => throw new IllegalArgumentException(s"${path.render}: a path of one member, a column of the entity")

  /** `BeforeSave` (1.1, WP14): the parts the save inserts or changes, then the root if anything changes; found by the
    * same diff the save makes, before it.
    */
  private def beforeSave(root: Root): Unit =
    val changes = pendingChanges(root).filter(_.kind != ChangeKind.Deleted)
    if changes.nonEmpty then
      val seen = new java.util.IdentityHashMap[Entity, Unit]()
      for c <- changes; e <- c.entity if !(e eq root) && !seen.containsKey(e) do
        seen.put(e, ())
        e match
          case b: BeforeSave => b.beforeSave(c.kind == ChangeKind.Inserted)
          case _             =>
      root match
        case b: BeforeSave => b.beforeSave(snapshotOf(root) == null)
        case _             =>

  /** Observers hear of the changes after the statement, or after the commit of the transaction they were made in (8.4). */
  private val committedChanges = mutable.ArrayBuffer.empty[Vector[EntityChange]]

  private def announce(m: EntityMapping, changes: Vector[EntityChange]): Unit =
    if changes.nonEmpty then
      wrote { w =>
        val table = m.base.table
        for c <- changes do
          w.aggregate(table, c.root.id.get)
          if c.kind == ChangeKind.Deleted then w.deleted(table)
      }
      if db.observers.nonEmpty then
        if pinned != null then committedChanges += changes
        else db.observers.foreach(_.saved(this, changes))

  private def write[T <: Root](roots: Seq[T], keep: Boolean = true): (Int, Vector[EntityChange]) =
    checkOpen("saveAll")
    checkWritable("save")
    roots.foreach(r => refuseDetached(r, "save"))
    if roots.isEmpty then (0, Vector.empty)
    else
      val m = mappingOf(roots.head).base // a hierarchy's variants are saved together (3.5)
      for r <- roots if !(mappingOf(r).base eq m) do
        throw new IllegalArgumentException(s"saveAll takes roots of one type: ${m.descriptor.name} and ${r.getClass.getName}")
      if roots.map(_.id.get).distinct.size != roots.size then
        throw new IllegalArgumentException("saveAll was given a root twice")
      if m.hasListIndexes then roots.foreach(r => stampIndexes(m, r))
      if db.hasBeforeSave(m) then roots.foreach(beforeSave)
      if m.hasOwnerPointers then roots.foreach(r => checkOwners(mappingOf(r), r))
      if m.hasRequired then roots.foreach(r => checkRequired(mappingOf(r), r))
      roots.foreach(db.validator.validate)
      val stmts              = db.statements(m)
      val (fresh, known)     = roots.partition(r => snapshotOf(r) == null)
      val insertDiff         = new Diff(stmts)
      val updateDiff         = new Diff(stmts)
      val inserts            = fresh.map(r => planInsert(m, r, insertDiff)).toVector
      val updates            = known.flatMap(r => planUpdate(m, r, snapshotOf(r).nn, updateDiff)).toVector
      insertDiff.resolveMoves()
      updateDiff.resolveMoves()
      insertDiff.checkMoves()
      updateDiff.checkMoves()
      for k <- stmts.tree.indices do
        val moved = updateDiff.delIds(k).intersect(insertDiff.insIds(k))
        if moved.nonEmpty then
          throw new IllegalArgumentException(s"${stmts.tree(k).path}: ${moved.head} moves to a new root; a move is a delete and an insert with a new id (3.1 rule 2)")
      def both(): Int =
        if inserts.nonEmpty then execute(m, inserts, insertDiff, insert = true, keep)
        if updates.nonEmpty then execute(m, updates, updateDiff, insert = false, keep)
        inserts.size + updates.size
      val changes = (if inserts.nonEmpty then insertDiff.changes.toVector else Vector.empty) ++
        (if updates.nonEmpty then updateDiff.changes.toVector else Vector.empty)
      val n =
        if inserts.nonEmpty && updates.nonEmpty && pinned == null then transaction { val k = both(); announce(m, changes); k }
        else { val k = both(); announce(m, changes); k }
      (n, changes)

  private def execute(m: EntityMapping, plans: Vector[Planned], diff: Diff, insert: Boolean, keep: Boolean): Unit =
    val params = Vector.newBuilder[String]
    params += Json.Arr(plans.map(_.rootJson)).render
    for k <- diff.statements.tree.indices do
      if insert then params += Json.Arr(diff.ins(k).toVector).render
      else
        params += Json.Arr(diff.del(k).toVector).render
        params += Json.Arr(diff.upd(k).toVector).render
        params += Json.Arr(diff.ins(k).toVector).render
    for j <- diff.statements.links.indices do
      if !insert then
        params += Json.Arr(diff.linkDel(j).toVector).render
        params += Json.Arr(diff.linkUpd(j).toVector).render
      params += Json.Arr(diff.linkIns(j).toVector).render
    val steps = if insert then diff.statements.insertSteps else diff.statements.updateSteps
    val rows =
      if steps.nonEmpty then executeSteps(m, plans, steps, params.result())
      else
        val text   = if insert then diff.statements.insert else diff.statements.update
        val answer = run(text, params.result(), f => mapWriteError(m, plans, f))
        if answer.isEmpty || answer.head == null then
          val p = plans.head
          throw new StaleAggregate(m.descriptor.name, p.root.id.get, p.root.version.get, "another writer saved it, or it was deleted")
        rowReader.elements(answer.head.nn).map(_.asInstanceOf[Json.Arr].elements)
    val byId = rows.map(r => m.id.codec.decode(r(0), binder).asInstanceOf[UUID] -> r).toMap
    val changes = mutable.ArrayBuffer.empty[(Entity, EntitySnapshot | Null, EntitySnapshot)]
    val versions = mutable.ArrayBuffer.empty[(Root, Long)]
    for p <- plans do
      val values = byId(p.root.id.get)
      versions += ((p.root, p.root.version.get))
      p.root.version.set(m.version.get.codec.decode(values(1), binder).asInstanceOf[Long])
      val owns = mappingOf(p.root)
      for (c, i) <- m.generated.zipWithIndex if owns.ownsColumn(c.column) do c.write(p.root, c.codec.decode(values(i + 2), binder))
      if keep then
        changes += ((p.root, p.before, new EntitySnapshot(columnsOf(mappingOf(p.root), p.root), p.states)))
        if !identity.contains((m.table, p.root.id.get)) then
          identity((m.table, p.root.id.get)) = p.root
          byMapping.getOrElseUpdate(m.table, mutable.ArrayBuffer.empty) += p.root
    changes ++= readGenerated(diff, byId)
    if keep then commitSnapshots(changes.toVector, versions.toVector)
    else for p <- plans do release(p.root, held = false) // `insert`: written, not kept; nothing to put back on rollback

  /** The `@Generated` values of the elements this save inserted (1.1, WP3, P1-F4), from the write's own answer (`byId`:
    * `[id, generated columns…]` per such element), set on the instances; their snapshots are taken again. Answers
    * `diff.after` with those snapshots replaced.
    */
  private def readGenerated(diff: Diff, byId: Map[UUID, Vector[Json]]): Vector[(Entity, EntitySnapshot | Null, EntitySnapshot)] =
    val tree  = diff.statements.tree
    val fresh = mutable.HashMap.empty[Entity, EntityMapping]
    for (c, k) <- tree.zipWithIndex if diff.insElements(k).nonEmpty && c.element.generated.nonEmpty do
      val xs = diff.insElements(k)
      val e  = c.element
      for x <- xs do
        val a = actual(e, x)
        for vs <- byId.get(a.idOf(x)) do
          for (col, i) <- e.generated.zipWithIndex if a.ownsColumn(col.column) do col.write(x, col.codec.decode(vs(i + 1), binder))
          fresh(x) = a
    if fresh.isEmpty then diff.after.toVector
    else diff.after.toVector.map { (x, before, after) =>
      fresh.get(x).fold((x, before, after))(a => (x, before, new EntitySnapshot(columnsOf(a, x), after.collections)))
    }

  /** A save as several statements (14.4): run in one transaction (or the caller's), each step's rows checked against
    * the diff. Answers one `[id, version, generated…]` per root. A failed check undoes the save: its own transaction
    * rolls back, a caller's becomes rollback-only, as after PostgreSQL's assertion (5.4).
    */
  private def executeSteps(m: EntityMapping, plans: Vector[Planned], steps: Vector[WriteStep], params: Vector[String]): Vector[Vector[Json]] =
    executeAggregateSteps(m, plans.map(p => p.root.id.get -> p.root.version.get), steps, params, f => mapWriteError(m, plans, f))

  private def executeAggregateSteps(m: EntityMapping, guards: Vector[(UUID, Long)], steps: Vector[WriteStep], params: Vector[String],
      onError: SqlFailure => Throwable): Vector[Vector[Json]] =
    def elements(k: Int): Int = rowReader.elements(params(k)).size
    def failed(t: Throwable): Throwable =
      rollbackOnly = true
      t
    def body: Vector[Vector[Json]] =
      var roots    = Vector.empty[Vector[Json]]
      val answered = Vector.newBuilder[Vector[Json]]
      // a checked step reads its rows from one parameter: with none there it touches nothing and is not sent (WP11b)
      for step <- steps if (step.check match
        case WriteCheck.Count(k)    => elements(k) > 0
        case WriteCheck.Answered(k) => elements(k) > 0
        case _                      => true) do
        val out = run(step.sql, params, onError)
        step.check match
          case WriteCheck.Roots =>
            roots = out.map(r => rowReader.elements(r.nn))
            if roots.size != guards.size then
              val written = roots.map(r => m.id.codec.decode(r(0), binder).asInstanceOf[UUID]).toSet
              val (id, version) = guards.find(p => !written.contains(p._1)).getOrElse(guards.head)
              if roots.isEmpty then
                throw new StaleAggregate(m.descriptor.name, id, version, "another writer saved it, or it was deleted")
              throw failed(new StaleAggregate(m.descriptor.name, id, version,
                "saveAll wrote nothing: this root was saved or deleted by another writer"))
          case WriteCheck.Count(k) => counted(k, out.size, step.sql)
          case WriteCheck.Answered(k) =>
            counted(k, out.size, step.sql)
            out.foreach(r => answered += rowReader.elements(r.nn))
          case WriteCheck.Unchecked => ()
      roots ++ answered.result()
    def counted(k: Int, n: Int, sql: String): Unit =
      val expected = elements(k)
      if n != expected then
        throw failed(new AggregateDamaged(m.descriptor.name, if guards.size == 1 then Some(guards.head._1) else None,
          new IllegalStateException(s"a statement of the save touched $n row(s), the diff named $expected: ${sql.linesIterator.next()}")))
    if pinned == null then transaction(body) else body

  /** The new snapshots take effect; inside a transaction they and the versions are provisional and are put back on
    * rollback (4.3 step 5).
    */
  private def commitSnapshots(changes: Vector[(Entity, EntitySnapshot | Null, EntitySnapshot)], versions: Vector[(Root, Long)]): Unit =
    // the editors first: what they wrote depends on the snapshots before this save
    if !editors.isEmpty then for (e, _, _) <- changes do editors.get(e) match
      case null => ()
      case t    => t.saved()
    for (e, before, after) <- changes do
      if !(before eq after) then e.ormSnapshot = after
    if pinned != null then
      provisional += { () =>
        if !editors.isEmpty then for (e, _, _) <- changes do editors.remove(e) // rolled back: read the stored languages again
        for (e, before, _) <- changes.reverseIterator do
          if !(e.ormSnapshot eq Detached) then e.ormSnapshot = before // a detached entity stays detached (F-C4-11)
        for (r, v) <- versions do r.version.set(v)
      }

  /** The assertion (5.4), `FailureKind.AssertionFailed`. With several roots it is also a partly stale `saveAll`: one more statement, on
    * failure only, tells which (the versions in the database against the expected ones).
    */
  private def mapWriteError(m: EntityMapping, plans: Vector[Planned], f: SqlFailure): Throwable = db.dialect.failure(f) match
    case FailureKind.AssertionFailed =>
      val stale =
        if plans.size == 1 || plans.forall(_.before == null) then None
        else
          val c = db.source.lease() // a connection of its own: a transaction's is aborted by now
          try
            val (text, ps) = prepared(db.statements(m).loadRoots, Seq(uuidArray(plans.map(_.root.id.get))))
            val found = c.query(text, ps.asInstanceOf[Seq[String]]).map { row =>
                val v = rowReader.elements(row.nn)
                m.id.codec.decode(v(0), binder).asInstanceOf[UUID] -> m.version.get.codec.decode(v(1), binder).asInstanceOf[Long]
              }.toMap
            plans.find(p => !found.get(p.root.id.get).contains(p.root.version.get))
          finally c.release(false)
      stale match
        case Some(p) =>
          new StaleAggregate(m.descriptor.name, p.root.id.get, p.root.version.get, "saveAll wrote nothing: this root was saved or deleted by another writer")
        case None =>
          new AggregateDamaged(m.descriptor.name, if plans.size == 1 then Some(plans.head.root.id.get) else None, f)
    case _ => defaultError(f)

  // ---- deleting (4.4) ----------------------------------------------------------------------------------------------

  def delete[T <: Root](root: T): Unit =
    checkOpen(s"delete ${root.id.get}")
    checkWritable("delete")
    refuseDetached(root, "delete")
    val m = mappingOf(root)
    root match
      case b: BeforeDelete => b.beforeDelete() // 1.1, WP14
      case _               =>
    val rows = run(db.statements(m).delete, Seq(root.id.get.toString, root.version.get.toString), deleteError)
    if rows.isEmpty then throw new StaleAggregate(m.descriptor.name, root.id.get, root.version.get, "another writer saved or deleted it")
    identity.remove((m.table, root.id.get))
    byMapping.get(m.table).foreach(_ -= root)
    val before = snapshotOf(root)
    root.ormSnapshot = null
    if pinned != null then provisional += { () =>
      root.ormSnapshot = before
      identity((m.table, root.id.get)) = root
    }
    announce(m, Vector(EntityChange(ChangeKind.Deleted, m.descriptor.name, root.id.get, m.descriptor.name, root, Some(root), Vector.empty)))

  /** Raises a loaded root's version by one now, without a change of its own (1.1, WP15, D-S5; JPA's
    * `OPTIMISTIC_FORCE_INCREMENT` and `PESSIMISTIC_FORCE_INCREMENT`): one guarded `update`, so that a writer that read
    * the old version is refused as stale, as when a part the version does not cover changed. Inside a transaction the
    * update holds the row's lock to its end and rolls back with it. `StaleAggregate` if the row is at another version or
    * gone; a root this session has not read is an `IllegalArgumentException`. No save observer hears of it: nothing of
    * the aggregate changed. Local edits stay pending for the next save.
    */
  def forceIncrement[T <: Root](root: T): Unit =
    checkOpen(s"forceIncrement ${root.id.get}")
    checkWritable("forceIncrement")
    val m    = mappingOf(root).base
    val snap = snapshotOf(root)
    if snap == null || snap.nn.readOnly then
      throw new IllegalArgumentException(s"${m.descriptor.name} ${root.id.get}: forceIncrement takes a root this session read (it has no version yet)")
    val was  = version(root)
    val rows = run(db.statements(m).forceIncrement, Seq(root.id.get.toString, was.toString))
    if rows.isEmpty then throw new StaleAggregate(m.descriptor.name, root.id.get, was, "another writer saved or deleted it")
    wrote(_.aggregate(m.table, root.id.get))
    val now     = rows.head.nn.toLong
    val vcol    = mappingOf(root).version.get
    val before  = snap.nn
    val local   = root.version.get
    root.ormSnapshot = new EntitySnapshot(before.columns.withValue(vcol, now), before.collections, before.readOnly)
    root.version.set(now)
    if pinned != null then provisional += { () =>
      if !(root.ormSnapshot eq Detached) then root.ormSnapshot = before
      root.version.set(local)
    }

  /** [[forceIncrement]] for each root, in order. */
  def forceIncrementAll(roots: Seq[Root]): Unit = roots.foreach(r => forceIncrement(r))
  // ---- transactions (4.5; 1.1, WP10: docs/uow/design.md 2) ---------------------------------------------------------

  /** Pins one connection from `BEGIN` to `COMMIT` or `ROLLBACK`; a failed statement makes the transaction
    * rollback-only. Nested calls join the outer transaction, whatever its options: the behaviour of 1.0.
    */
  def transaction[A](body: => A): A =
    if pinned != null then body else begin(TransactionOptions(), body)

  /** A transaction with options (design 2.1): `Required` joins a running one (refusing a read-write call inside a
    * read-only one and another isolation level, tightening a shorter time-out) or begins one; `Mandatory` only joins;
    * `RequiresNew` runs `body` in a new session of the same database and scope, its own transaction, closed afterwards
    * (design 2.2). The body gets the session it runs in.
    */
  def transactionWith[A](asked: TransactionOptions)(body: Session ?=> A): A =
    checkOpen("transaction")
    val options = reading(asked)
    options.propagation match
      case Propagation.RequiresNew =>
        if pinned != null then
          if db.source.singleConnection then
            throw new IllegalStateException("RequiresNew inside a transaction: this source has one connection (design 7)")
          if !db.dialect.requiresNewInside(txOptions.nn.readOnly) then
            throw new IllegalStateException(
              s"RequiresNew inside a write transaction on ${db.dialect.name}: the inner one would wait for the outer one's write lock (design 7)")
        val inner = new Session(db, readOnly, scope)
        inner.defaultBatchSize = defaultBatchSize
        inner.reads = reads
        try inner.transactionWith(options.copy(propagation = Propagation.Required))(body)
        finally inner.close()
      case Propagation.Mandatory if pinned == null =>
        throw new IllegalStateException("Mandatory: no transaction is running (design 2.1)")
      case _ if pinned != null =>
        if txOptions.nn.readOnly && !options.readOnly then
          throw new IllegalStateException("a read-write transaction cannot join a read-only one (design 2.1)")
        if options.isolation.isDefined && options.isolation != txOptions.nn.isolation then
          throw new IllegalStateException(
            s"isolation ${options.isolation.get} cannot join a transaction of ${txOptions.nn.isolation.fold("the default")(_.toString)} (design 2.1)")
        options.timeout.foreach(t => deadline = math.min(deadline, System.nanoTime() + t.toNanos))
        body(using this)
      case _ =>
        begin(options, body(using this))

  /** A transaction of a session that reads every space is a read-only one for the database too (8.1.1). */
  private def reading(options: TransactionOptions): TransactionOptions =
    if scope.everySpace && !options.readOnly then options.copy(readOnly = true) else options

  private def begin[A](options: TransactionOptions, body: => A): A =
    openTransaction(options)
    val result =
      try body
      catch
        case t: Throwable =>
          endTransaction(commit = false, t)
          throw t
    endTransaction(commit = true, null)
    result

  /** Begins a transaction that is not bound to a body: the unit of work's (design 4), ended by [[endTransaction]]. */
  private[orm] def openTransaction(asked: TransactionOptions): Unit =
    checkOpen("transaction")
    val options = reading(asked)
    if pinned != null then throw new IllegalStateException("a transaction is running already (design 4)")
    val c = db.source.lease()
    try
      if options.readOnly then c.beginReadOnly() else c.begin()
    catch
      case t: Throwable =>
        c.release(true)
        throw t
    pinned = c
    txOptions = options
    deadline = options.timeout.fold(Long.MaxValue)(t => System.nanoTime() + t.toNanos)
    rollbackOnly = false
    provisional.clear()
    committedChanges.clear()
    writes = null
    beforeHooks.clear()
    afterHooks.clear()
    try for st <- db.dialect.begin(options, c.serverVersion) do c.query(st, Nil)
    catch
      case t: Throwable =>
        endTransaction(commit = false, t)
        throw t

  /** Ends the running transaction: commits it when `commit` and no `failure` (the before hooks, the deadline and a
    * rollback-only state may still turn it into a rollback), else rolls it back; then the observers and the after
    * hooks. Throws `failure`, or what made the commit fail, or the first failing after hook; a rollback asked for
    * without a failure throws only a failing hook.
    */
  private[orm] def endTransaction(commit: Boolean, failure0: Throwable | Null): Unit =
    val c       = pinned.nn
    val options = txOptions.nn
    var broken  = false
    var outcome = Outcome.RolledBack
    var failure = failure0
    try
      if commit && failure == null then
        if rollbackOnly then throw new IllegalStateException("a statement of this transaction failed; it was rolled back (4.5)")
        var i = 0
        while i < beforeHooks.size do // a hook may add another
          beforeHooks(i)()
          i += 1
        checkDeadline()
        try c.commit()
        catch
          case f: SqlFailure if f.lostDuringCommit =>
            broken = true
            outcome = Outcome.Unknown
            throw new CommitUnknown(f)
        outcome = Outcome.Committed
        provisional.clear()
      else throw RollBack
    catch
      case t: Throwable =>
        if !(t eq RollBack) && !(t eq failure0) then failure = t
        if !broken then
          try c.rollback()
          catch case _: Throwable => broken = true
        provisional.reverseIterator.foreach(_())
        provisional.clear()
        committedChanges.clear()
    finally
      if !broken then
        for st <- db.dialect.end(options) do
          try c.query(st, Nil) catch case _: Throwable => broken = true
      pinned = null
      txOptions = null
      deadline = Long.MaxValue
      beforeHooks.clear()
      c.release(broken)
    // the live queries first: they only take note, and a commit lost in flight may have happened (8.5)
    val written = writes
    writes = null
    if written != null && outcome != Outcome.RolledBack then db.liveQueries.committed(written.nn)
    // committed: the observers hear of what it wrote, in order (8.4), then the hooks (design 2.4)
    if outcome == Outcome.Committed then
      val committed = committedChanges.toVector
      committedChanges.clear()
      for changes <- committed do db.observers.foreach(_.saved(this, changes))
    val hooks = afterHooks.toVector
    afterHooks.clear()
    var hookFailure: Throwable | Null = null
    for h <- hooks do
      try h(outcome)
      catch case t: Throwable => if hookFailure == null then hookFailure = t else hookFailure.nn.addSuppressed(t)
    if failure != null then
      if hookFailure != null then failure.nn.addSuppressed(hookFailure.nn)
      throw failure.nn
    if hookFailure != null then throw hookFailure.nn

  /** Whether a `transaction` of this session is running (4.5). */
  def inTransaction: Boolean = pinned != null

  /** Runs `f` after the body of the outermost running transaction, before `COMMIT`; a failure rolls back and reaches
    * the caller (design 2.4). Outside a transaction an `IllegalStateException`.
    */
  def beforeCommit(f: => Unit): Unit = { requireTransaction("beforeCommit"); beforeHooks += (() => f) }
  /** Runs `f` after the running transaction committed, after the save observers (design 2.4). */
  def afterCommit(f: => Unit): Unit = { requireTransaction("afterCommit"); afterHooks += (o => if o == Outcome.Committed then f) }
  /** Runs `f` after the running transaction rolled back, also after a time-out or a failed commit (design 2.4). */
  def afterRollback(f: => Unit): Unit = { requireTransaction("afterRollback"); afterHooks += (o => if o == Outcome.RolledBack then f) }
  /** Runs `f` with the outcome after the running transaction ended, `Unknown` after a commit lost in flight. */
  def afterCompletion(f: Outcome => Unit): Unit = { requireTransaction("afterCompletion"); afterHooks += f }

  private def requireTransaction(what: String): Unit =
    if pinned == null then throw new IllegalStateException(s"$what needs a running transaction (design 2.4)")

  /** The deadline of a transaction with a time-out (design 2.3): before each statement and before `COMMIT`. */
  private def checkDeadline(): Unit =
    if pinned != null && System.nanoTime() > deadline then
      rollbackOnly = true
      throw new TransactionTimedOut(txOptions.nn.timeout.getOrElse(scala.concurrent.duration.Duration.Zero))

  /** Saves and deletes are refused in a read-only transaction before any statement (design 2.3), and in a live query,
    * which would wake itself for ever (8.5), and in a session that reads every space (8.1.1).
    */
  private[orm] def checkWritable(what: => String): Unit =
    if scope.everySpace then
      throw new IllegalStateException(s"$what in a session that reads every space, which writes nothing (8.1.1)")
    if reads != null then throw new IllegalStateException(s"$what in a live query, whose body only reads (8.5)")
    if pinned != null && txOptions.nn.readOnly then
      throw new IllegalStateException(s"$what in a read-only transaction (design 2.3)")

  // ---- owner pointers (1.1, WP6, 14.3) -----------------------------------------------------------------------------

  /** New entities whose holders this session hooked (WP6); a loaded or saved one is hooked when it has a snapshot. */
  private val adopted = mutable.HashSet.empty[Ident]

  private def hooked(e: Entity): Boolean = snapshotOf(e) != null || adopted.contains(new Ident(e))

  private[orm] def actualOf(m: EntityMapping, x: Any): EntityMapping = actual(m, x)

  /** Hooks the holders of `e` whose elements have `@Owner` (Property 7.10); one registered by another session stays. */
  private def hookHolders(m: EntityMapping, e: Entity): Unit =
    for c <- actual(m, e).collections if c.element.ownerPointer.isDefined do
      try c.containment(e, new OwnerHook(this, e, c))
      catch case _: com.anjunar.scalaee.property.PropertyException => () // hooked already, by an earlier session

  /** A new entity the ORM meets (entering a hooked holder, or saved): its holders hooked, the pointers of what they
    * hold now set, at every level.
    */
  private[orm] def adopt(m: EntityMapping, e: Entity): Unit =
    if !hooked(e) then
      adopted += new Ident(e)
      hookHolders(m, e)
      for c <- actual(m, e).collections if c.isLoaded(e) do
        for x <- c.elements(e) do
          val xm = actual(c.element, x)
          xm.setOwner(x, Some(e))
          adopt(xm, x.asInstanceOf[Entity])

  /** Sets the `@Owner` members of a new aggregate now and keeps them from now on (1.1, 14.3), before its first save,
    * which does the same: the ORM meets a new aggregate only there. Refuses one that points elsewhere. Answers `root`.
    */
  def track[T <: Root](root: T): T =
    val m = mappingOf(root)
    if m.base.hasOwnerPointers then checkOwners(m, root)
    root

  /** Before a save (14.3): every `@Owner` in the aggregate's loaded holders points at the entity that holds it, or at
    * nothing yet (a new aggregate's), which it then gets; one that points elsewhere is refused before any SQL.
    */
  private def checkOwners(m: EntityMapping, e: Entity): Unit =
    for c <- actual(m, e).collections if c.isLoaded(e) do
      for x <- c.elements(e) do
        val xm = actual(c.element, x)
        xm.ownerOf(x) match
          case Some(o) if !(o.asInstanceOf[AnyRef] eq e) =>
            throw new IllegalStateException(s"${c.path}: the @Owner of ${xm.idOf(x)} points at another entity; the ORM keeps it from containment (14.3)")
          case _ => xm.setOwner(x, Some(e))
        checkOwners(xm, x.asInstanceOf[Entity])
    if !hooked(e) then
      adopted += new Ident(e)
      hookHolders(m, e)

  // ---- insert, detach, clear (1.1, F-C4-11) ------------------------------------------------------------------------

  /** Writes a new aggregate as `save` does (validation, `BeforeSave`, `@Owner`, `@Generated` values and the version set
    * on the instance, inside the current transaction if there is one) but keeps nothing of it: the root does not enter
    * the identity map and takes no snapshot, so a bulk write in one transaction (a file's chunks) holds no more memory
    * than its largest root. Afterwards the instance is detached: `save`, `delete` and `pendingChanges` refuse it, a
    * `get` or `find` of its id loads a new instance, and its collections are as they were (a new root's are loaded).
    * Save observers still hear of the insert; inside a transaction they hold the changes until it ends.
    *
    * A rollback removes the row and leaves the session as it was: it never held the root, and the instance stays
    * detached. An aggregate that was read or saved is refused: `save` writes its changes.
    */
  def insert[T <: Root](root: T): Unit =
    checkOpen(s"insert ${root.id.get}")
    refuseDetached(root, "insert")
    if snapshotOf(root) != null then
      throw new IllegalArgumentException(s"${mappingOf(root).descriptor.name} ${root.id.get}: insert takes a new root; this one was read or saved, save it")
    write(Seq(root), keep = false)

  /** Lets go of a root this session holds (read or saved): out of the identity map, its snapshot and those of its owned
    * entities dropped, so the session no longer keeps it in memory. A root with changes no `save` wrote (or translation
    * edits) is refused, unless `discard`: the changes are then dropped, never written. Afterwards the instance is
    * detached: `save`, `delete` and `pendingChanges` refuse it, a collection it had not loaded is `NotLoaded`, and a
    * `get` or `find` of its id loads a new instance. Detaching a detached root does nothing; one this session does not
    * hold is an `IllegalArgumentException`.
    *
    * Inside a transaction a rollback leaves a detached root detached (its version is put back, as the database's is);
    * what a save in the same transaction recorded to put back on rollback is kept until the transaction ends, so for a
    * bulk write in one transaction `insert` keeps memory flat, `save` then `detach` does not.
    */
  def detach[T <: Root](root: T, discard: Boolean = false): Unit =
    checkOpen(s"detach ${root.id.get}")
    if !(root.ormSnapshot eq Detached) then
      val m = mappingOf(root).base
      identity.get((m.table, root.id.get)) match
        case Some(r) if r eq root =>
          if !discard then
            for line <- unsaved(root) do
              throw new IllegalStateException(s"$line: detach would drop changes no save wrote; save it first, or detach(root, discard = true)")
          release(root, held = true)
        case _ =>
          throw new IllegalArgumentException(s"${m.descriptor.name} ${root.id.get}: detach takes a root this session holds (read or saved)")

  /** [[detach]] for every root this session holds, and every entity it read: the identity map and the references read
    * are emptied. Refuses, changing nothing, while a root has changes no `save` wrote, unless `discard`.
    */
  def clear(discard: Boolean = false): Unit =
    checkOpen("clear")
    val roots = identity.values.toVector
    if !discard then
      val lines = roots.flatMap(unsaved)
      if lines.nonEmpty then
        throw new IllegalStateException(s"clear would drop changes no save wrote in ${lines.size} root(s); save them first, " +
          s"or clear(discard = true):\n  ${lines.sorted.mkString("\n  ")}")
    for b <- byMapping.values; e <- b do e.ormSnapshot = Detached
    for r <- roots do release(r, held = false)
    identity.clear(); byMapping.clear(); pending.clear(); editors.clear(); adopted.clear(); valueSnapshots.clear(); spaces.clear()

  /** The root's changes no save wrote, as one line; none for a read-only one (it cannot be saved). */
  private def unsaved(root: Root): Option[String] =
    val snap = snapshotOf(root)
    if readOnly || snap == null || snap.nn.readOnly then None
    else
      val m      = mappingOf(root)
      val cs     = pendingChanges(root)
      val editor = editors.get(root) match
        case null => false
        case t    => m.columns.exists(c => c.localized && t.dirty(c))
      if cs.isEmpty && !editor then None
      else Some(s"${m.descriptor.name} ${root.id.get}: " + (cs.map(c => s"${c.kind} ${c.path}").distinct ++
        (if editor then Vector("translation edits") else Vector.empty)).mkString(", "))

  /** Marks `root`'s aggregate (its loaded owned entities, at every level) detached and forgets it: the identity map, the
    * editors, the adopted set and, where `held`, the entities read for batch loading.
    */
  private def release(root: Root, held: Boolean): Unit =
    val all = new java.util.IdentityHashMap[Entity, java.lang.Boolean]()
    def walk(m: EntityMapping, e: Entity): Unit =
      if all.put(e, java.lang.Boolean.TRUE) == null then
        for c <- actual(m, e).collections if c.isLoaded(e); x <- c.elements(e) do walk(c.element, x.asInstanceOf[Entity])
    walk(mappingOf(root), root)
    val m = mappingOf(root).base
    identity.get((m.table, root.id.get)) match
      case Some(r) if r eq root => identity.remove((m.table, root.id.get))
      case _                    => ()
    if held then for b <- byMapping.values do b.filterInPlace(e => !all.containsKey(e))
    all.keySet.forEach { e =>
      e.ormSnapshot = Detached
      if !editors.isEmpty then editors.remove(e)
      if adopted.nonEmpty then adopted -= new Ident(e)
    }

  private def refuseDetached(root: Root, what: String): Unit =
    if root.ormSnapshot eq Detached then
      throw new IllegalStateException(s"${mappingOf(root).descriptor.name} ${root.id.get} was detached from its session (insert, " +
        s"detach or clear); $what refuses it: load it again with get or find and change that instance")

  private def checkAttached(owner: Entity, path: => String): Unit =
    if owner.ormSnapshot eq Detached then
      throw new NotLoaded(path, "its entity was detached from the session (insert, detach or clear); load it again")

  // ---- end ---------------------------------------------------------------------------------------------------------

  /** Writes nothing (4.1 rule 2). Afterwards an unloaded collection or reference fails with `NotLoaded`. */
  def close(): Unit =
    if !closed && !readOnly then
      val sink = db.development
      if sink != null then reportUnsaved(sink.nn)
    closed = true

  /** The development mode's report (4.1): the loaded roots with changes no `save` wrote. */
  private def reportUnsaved(sink: String => Unit): Unit =
    val lines = identity.values.toVector.flatMap { r =>
      scala.util.Try(pendingChanges(r)).toOption.filter(_.nonEmpty).map { cs =>
        s"${mappingOf(r).descriptor.name} ${r.id.get}: ${cs.map(c => s"${c.kind} ${c.path}" + (if c.properties.isEmpty then "" else c.properties.map(_.property).mkString(" (", ", ", ")"))).distinct.mkString(", ")}"
      }
    }
    if lines.nonEmpty then
      sink(s"[scala-ee-orm] a session closed with ${lines.size} unsaved root(s) after $statementCount statement(s); closing writes nothing, call save (4.1):\n  " +
        lines.sorted.mkString("\n  "))

  def isClosed: Boolean = closed

object Session:
  /** The session in scope: `summon[Session]`. */
  def current(using s: Session): Session = s

  /** A quoted or a plain SQL identifier (`checkScopedTables`). */
  private[orm] val Identifier: scala.util.matching.Regex = """"((?:[^"]|"")+)"|([A-Za-z_][A-Za-z0-9_$]*)""".r

  /** The identifiers of an SQL text, a plain one in the database's lower case. */
  private[orm] def named(sql: String): Iterator[String] = Identifier.findAllMatchIn(sql)
    .map(name)

  private def name(m: scala.util.matching.Regex.Match): String =
    if m.group(1) != null then m.group(1).replace("\"\"", "\"") else m.group(2).toLowerCase

  /** The names an SQL text gives with their schema, as `public.page`: what stands before the dot is no table's name and
    * no alias, so it stands nowhere in the text without a dot after it. An alias's column, `p.page`, is none.
    */
  private[orm] def qualified(sql: String): Vector[(String, String)] =
    val all  = Identifier.findAllMatchIn(sql).toVector
    def dotted(m: scala.util.matching.Regex.Match) = sql.substring(m.end).stripLeading.startsWith(".")
    val bare = all.filterNot(dotted).map(name).toSet
    all.lazyZip(all.drop(1)).toVector.collect { case (a, b) if dotted(a) && sql.substring(a.end, b.start).forall(c => c == '.' || c.isWhitespace) && !bare(name(a)) =>
      (name(a), name(b)) }

/** The mark of an entity a session let go of (`insert`, `detach`, `clear`; F-C4-11), in place of its snapshot. */
private[orm] object Detached

/** The signal of a rollback asked for without a failure (`Session.endTransaction`). */
private[orm] object RollBack extends scala.util.control.ControlThrowable

/** An entity by identity, for the session's set of adopted new entities (WP6): entities may define `equals`. */
private[orm] final class Ident(val x: AnyRef):
  override def hashCode: Int = System.identityHashCode(x)
  override def equals(o: Any): Boolean = o match
    case i: Ident => i.x eq x
    case _        => false

/** The containment hook of an owned holder whose elements have `@Owner` (1.1, WP6, 14.3; Property 7.10, XR-O5): sets an
  * entering element's owner, adopting a new one, and clears a leaving one's if it still points at this owner and the
  * holder does not hold it still (a list may hold an element twice for a moment).
  */
private[orm] final class OwnerHook(session: Session, owner: Entity, c: CollectionMapping)
    extends com.anjunar.scalaee.property.Containment[Any]:
  private def each(x: Any)(f: Any => Unit): Unit =
    if c.holding == com.anjunar.scalaee.orm.core.Holding.One then x.asInstanceOf[Option[Any]].foreach(f) else f(x)

  def left(x: Any): Unit = each(x) { y =>
    val m = session.actualOf(c.element, y)
    if m.ownerOf(y).exists(_.asInstanceOf[AnyRef] eq owner) &&
        !(c.ordered && c.elements(owner).exists(_.asInstanceOf[AnyRef] eq y.asInstanceOf[AnyRef])) then m.setOwner(y, None)
  }

  def entered(x: Any): Unit = each(x) { y =>
    val m = session.actualOf(c.element, y)
    m.setOwner(y, Some(owner))
    session.adopt(m, y.asInstanceOf[Entity])
  }
