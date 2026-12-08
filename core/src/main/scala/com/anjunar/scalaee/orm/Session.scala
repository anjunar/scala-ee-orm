package com.anjunar.scalaee.orm

import java.util.UUID

import scala.collection.mutable

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.core.{CollectionMapping, ColumnMapping, EntityMapping, Mapping, RefBinder, Statements}
import com.anjunar.scalaee.orm.spi.{ConnectionSource, DbConnection, SqlFailure}
import com.anjunar.scalaee.property.{ListProperty, ReadOnlyListProperty, Subscription}
import com.anjunar.scalaee.property.internal.Context
import com.anjunar.scalaee.property.resolution.PropertyResolver
import com.anjunar.scalaee.reflection.{ClassDescriptor, Reflection, TypeToken}

/** The application-scoped part (4.1): the mapping model, the statement texts, the connection source. */
final class Database(val source: ConnectionSource, val defaultBatchSize: Int = 1):
  val mapping: Mapping = new Mapping(new PropertyResolver)
  private val texts    = mutable.HashMap.empty[String, Statements]

  def statements(root: EntityMapping): Statements = synchronized:
    texts.getOrElseUpdate(root.descriptor.id.value, new Statements(root))

  def mappingOf(d: ClassDescriptor[?]): EntityMapping = synchronized(mapping.of(d))

  def openSession(): Session = new Session(this)

  /** A session for `body`, closed after it (4.1). Closing writes nothing. */
  def session[A](body: Session ?=> A): A =
    val s = openSession()
    try body(using s)
    finally s.close()

  /** The laboratory's schema for these roots (phase 3 derives and validates it properly). Drops what is there. */
  def recreateSchema(roots: ClassDescriptor[?]*): Unit =
    val stmts = roots.map(d => statements(mappingOf(d)))
    val c     = source.lease()
    try
      for s <- stmts.reverse; e <- s.root.collections do c.query(s"drop table if exists ${e.element.quotedTable} cascade", Nil)
      for s <- stmts.reverse do c.query(s"drop table if exists ${s.root.quotedTable} cascade", Nil)
      for s <- stmts; d <- s.ddl do
        try c.query(d, Nil)
        catch case f: SqlFailure => throw new DatabaseError(f.sqlState, s"${f.getMessage} in: $d", f)
    finally c.release(false)

/** The ORM's snapshot of a root (3.3): its columns as last read or written, and the state of each owned collection. */
private[orm] final class RootSnapshot(var columns: Map[String, Json], val collections: mutable.LinkedHashMap[String, CollectionState])

/** An owned collection's state (4.2): unloaded until first access; once loaded, the elements as last read or written.
  *
  * This is the stand-in for XR-O2 (an unloaded state inside Property's collection holder, not built): the ORM keeps the
  * state beside the holder, so a plain read of the holder does not load. The holder is empty while unloaded; access
  * loads through `Session.load` or `holder.loaded`. A write to an unloaded holder is noticed (`onInvalidate`) and
  * refused at the next load or save, so that the diff never mistakes it for the whole collection.
  */
private[orm] final class CollectionState(val mapping: CollectionMapping, val session: Session):
  var loaded: Boolean                        = false
  var elements: Vector[ElementSnapshot]      = Vector.empty
  var writtenWhileUnloaded: Boolean          = false
  var hydrating: Boolean                     = false
  var subscription: Subscription | Null      = null

private[orm] final class ElementSnapshot(val id: UUID, val position: Int, val columns: Map[String, Json])

/** A request's or a job step's unit of work (4.1): an identity map, at most one transaction, no connection between
  * operations. One direct-style API on every platform (Q-O5).
  */
final class Session private[orm] (val db: Database):
  /** How many owners or references one load step serves where no `@BatchSize` says (Q-O14). */
  var defaultBatchSize: Int = db.defaultBatchSize

  private val identity  = mutable.HashMap.empty[(String, UUID), Root]
  private val byMapping = mutable.LinkedHashMap.empty[String, mutable.ArrayBuffer[Root]]
  private val pending   = mutable.HashMap.empty[String, mutable.LinkedHashSet[UUID]] // references read, targets not loaded
  private val holders   = new java.util.IdentityHashMap[AnyRef, (Root, CollectionState)]
  private var closed    = false
  private var pinned: DbConnection | Null = null
  private var rollbackOnly                 = false
  private val provisional                  = mutable.ArrayBuffer.empty[() => Unit]

  /** Statements this session sent, for the tests of 4.2 (one per load step, none on a second access). */
  var statementCount: Int = 0
  /** The statements as sent, newest last (for the report). */
  val log: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty

  // ---- running statements ------------------------------------------------------------------------------------------

  private def run(sql: String, params: Seq[String], onError: SqlFailure => Throwable = defaultError): Vector[String | Null] =
    statementCount += 1
    log += sql.linesIterator.next()
    val c       = pinned
    val leased  = if c == null then db.source.lease() else c
    var broken  = false
    try leased.query(sql, params)
    catch
      case f: SqlFailure =>
        if c != null then rollbackOnly = true
        throw onError(f)
      case t: Throwable =>
        broken = true
        if c != null then rollbackOnly = true
        throw t
    finally if c == null then leased.release(broken)

  private def defaultError(f: SqlFailure): Throwable = f.sqlState match
    case "23505" => new UniqueViolation(f.constraint.getOrElse("?"), f)
    case _       => new DatabaseError(f.sqlState, f.getMessage, f)

  private def uuidArray(ids: Iterable[UUID]): String = ids.mkString("{", ",", "}")

  // ---- mapping and identity -----------------------------------------------------------------------------------------

  private def mappingOf(entity: Any): EntityMapping =
    db.mappingOf(Reflection.ofInstance(entity.asInstanceOf[AnyRef]).getOrElse(
      throw new MappingException(s"${entity.getClass.getName} is not described by Reflection")))

  private def snapshotOf(root: Root): RootSnapshot | Null = root.ormSnapshot.asInstanceOf[RootSnapshot | Null]

  private def checkOpen(what: => String): Unit =
    if closed then throw new NotLoaded(what, "the session is closed")

  private def checkMayWait(what: => String): Unit =
    val ctx = Context.current
    if ctx.batchDepth > 0 || ctx.delivering then throw new LoadInBatch(what)

  private val binder: RefBinder = new RefBinder:
    def bind(target: EntityMapping, id: UUID): Ref[?] =
      if !identity.contains((target.table, id)) then pending.getOrElseUpdate(target.table, mutable.LinkedHashSet.empty) += id
      Ref.bound[Root](id, key => resolveReference(target, key))

  // ---- loading (4.2) -----------------------------------------------------------------------------------------------

  /** The root, or `None` (4.2). One statement unless it is in the identity map. */
  def find[T <: Root](id: UUID)(using t: TypeToken[T]): Option[T] =
    checkOpen(s"find ${t.tpe.show}")
    val m = db.mappingOf(Reflection.of[T])
    identity.get((m.table, id)) match
      case Some(r) => Some(r.asInstanceOf[T])
      case None    => loadRoots(m, Seq(id)).headOption.map(_.asInstanceOf[T])

  /** The root, or `NotFound`. `lock`: a locking load, inside a transaction (4.5): the lock, then the load. */
  def get[T <: Root](id: UUID, lock: Boolean = false)(using t: TypeToken[T]): T =
    if lock then
      if pinned == null then throw new IllegalStateException("a locking load needs a transaction (4.5)")
      val m = db.mappingOf(Reflection.of[T])
      if run(db.statements(m).lock, Seq(id.toString)).isEmpty then throw new NotFound(m.descriptor.name, id)
    find[T](id).getOrElse(throw new NotFound(Reflection.of[T].name, id))

  private def loadRoots(m: EntityMapping, ids: Seq[UUID]): Vector[Root] =
    val rows = run(db.statements(m).loadRoots, Seq(uuidArray(ids)))
    rows.map(r => hydrateRoot(m, Json.parse(r.nn).asInstanceOf[Json.Arr].elements))

  private def hydrateRoot(m: EntityMapping, values: Vector[Json]): Root =
    val id = m.id.codec.decode(values(0), binder).asInstanceOf[UUID]
    identity.get((m.table, id)) match
      case Some(r) => r // identity (4.1 rule 1): the instance this session holds, with its local edits
      case None =>
        val e = m.newInstance().asInstanceOf[Root]
        for (c, i) <- m.columns.zipWithIndex do c.write(e, c.codec.decode(values(i), binder))
        val snap = new RootSnapshot(m.columns.map(c => c.column -> c.read(e)).toMap, mutable.LinkedHashMap.empty)
        for c <- m.collections do snap.collections(c.name) = unloaded(e, c)
        e.ormSnapshot = snap
        remember(m, e)
        e

  private def remember(m: EntityMapping, e: Root): Unit =
    val id = m.idOf(e)
    identity((m.table, id)) = e
    byMapping.getOrElseUpdate(m.table, mutable.ArrayBuffer.empty) += e
    pending.get(m.table).foreach(_ -= id)

  private def unloaded(owner: Root, c: CollectionMapping): CollectionState =
    val state  = new CollectionState(c, this)
    val holder = c.holder(owner)
    holders.put(holder, (owner, state))
    state.subscription = holder.onInvalidate(() => if !state.hydrating && !state.loaded then state.writtenWhileUnloaded = true)
    state

  private def loadedState(owner: Root, c: CollectionMapping, elements: Vector[ElementSnapshot]): CollectionState =
    val state = new CollectionState(c, this)
    state.loaded = true
    state.elements = elements
    holders.put(c.holder(owner), (owner, state))
    state

  private def version(snap: RootSnapshot, m: EntityMapping): Long =
    m.version.get.codec.decode(snap.columns(m.version.get.column), binder).asInstanceOf[Long]

  /** Loads `owner`'s collection `c` and the same collection of up to `@BatchSize - 1` further owners of this session
    * that still have it unloaded, in one statement (4.2, Q-O14). Fails with `StaleAggregate` if the accessed owner's
    * root changed since it was loaded; other owners whose root changed stay unloaded.
    */
  private def loadCollection(owner: Root, state: CollectionState): Unit =
    val c    = state.mapping
    val m    = c.owner
    val path = s"${c.path} of ${m.idOf(owner)}"
    checkOpen(path)
    if state.writtenWhileUnloaded then
      throw new NotLoaded(path, "it was written before it was loaded; load it first (the stand-in for XR-O2 cannot merge)")
    checkMayWait(path)
    val n = math.max(1, c.batchSize.getOrElse(defaultBatchSize))
    val others = byMapping.getOrElse(m.table, mutable.ArrayBuffer.empty).iterator
      .filter(o => !(o eq owner))
      .filter { o =>
        val s = snapshotOf(o)
        s != null && s.collections.get(c.name).exists(x => !x.loaded && !x.writtenWhileUnloaded && (x.session eq this))
      }
      .take(n - 1).toVector
    val chunk = owner +: others
    val rows  = run(db.statements(m).loadCollection(c), Seq(uuidArray(chunk.map(m.idOf))))
    val e     = c.element
    var found = false
    for row <- rows do
      val values = Json.parse(row.nn).asInstanceOf[Json.Arr].elements
      val id     = m.id.codec.decode(values(0), binder).asInstanceOf[UUID]
      val now    = m.version.get.codec.decode(values(1), binder).asInstanceOf[Long]
      val o      = identity((m.table, id))
      val snap   = snapshotOf(o).nn
      val st     = snap.collections(c.name)
      if o eq owner then found = true
      if now != version(snap, m) then
        if o eq owner then throw new StaleAggregate(m.descriptor.name, id, version(snap, m), s"the root is at version $now; ${c.name} would mix two states")
      else if !st.loaded then
        val elements = values(2).asInstanceOf[Json.Arr].elements.map { ej =>
          val ev = ej.asInstanceOf[Json.Arr].elements
          val x  = e.newInstance()
          for (col, i) <- e.columns.zipWithIndex do col.write(x, col.codec.decode(ev(i), binder))
          x
        }
        st.loaded = true
        st.hydrating = true
        try c.holder(o).setAll(elements)
        finally st.hydrating = false
        st.elements = elements.zipWithIndex.map((x, i) => new ElementSnapshot(e.idOf(x), i, e.written.map(col => col.column -> col.read(x)).toMap))
    if !found then throw new StaleAggregate(m.descriptor.name, m.idOf(owner), version(snapshotOf(owner).nn, m), "the root was deleted")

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
        identity.getOrElse((target.table, id), throw new NotFound(target.descriptor.name, id))

  /** Loads `owner`'s collection now, with the same chunking (4.2, Q-O13): for code that must not load later. */
  def load[T <: Root](owner: T, member: T => ReadOnlyListProperty[?]): Unit =
    val holder = member(owner)
    holders.get(holder) match
      case null              => throw new IllegalArgumentException("not an owned collection of an entity this session loaded")
      case (o, state) if !state.loaded => loadCollection(o, state)
      case _                 => ()

  /** The holder, loaded: the stand-in for "the first access loads" until Property has an unloaded state (XR-O2). */
  extension [E](holder: ListProperty[E])
    def loaded: ListProperty[E] =
      holders.get(holder) match
        case null                        => holder // not an ORM collection, or one of a new aggregate
        case (o, state) if !state.loaded => loadCollection(o, state); holder
        case _                           => holder

  // ---- saving (4.3, 5.2) -------------------------------------------------------------------------------------------

  private def obj(fields: Iterable[(String, Json)]): Json = new Json.Obj(fields.toVector)

  private def elementJson(e: EntityMapping, x: Any, position: Int, mask: Option[Iterable[String]]): Json =
    obj(Seq(e.id.column -> e.id.read(x), "position" -> Json.Num(position)) ++
      mask.map(m => "m" -> obj(m.map(_ -> Json.True))).toSeq ++
      e.written.map(c => c.column -> c.read(x)))

  /** Saves `root` (4.3): an insert for a new aggregate, else the diff against its snapshot in one statement with the
    * version guard; nothing when nothing changed. Returns whether a statement ran. `StaleAggregate` when the database
    * is not at the expected version, `AggregateDamaged` when its rows are not what the snapshot said (5.4).
    */
  def save[T <: Root](root: T): Boolean =
    checkOpen(s"save ${root.id.get}")
    val m    = mappingOf(root)
    val snap = snapshotOf(root)
    if snap == null then insert(m, root) else update(m, root, snap)

  private def insert(m: EntityMapping, root: Root): Boolean =
    if root.version.get != -1L then
      throw new IllegalStateException(s"${m.descriptor.name} ${root.id.get} has a version but no snapshot; 1.0 does not save it (Q-O3)")
    val params = Vector.newBuilder[String]
    params += Json.Arr.of(obj(Seq(m.id.column -> m.id.read(root)) ++ m.written.map(c => c.column -> c.read(root)))).render
    val elements = m.collections.map { c =>
      val xs = c.holder(root).snapshot
      params += Json.Arr(xs.zipWithIndex.map((x, i) => elementJson(c.element, x, i, None))).render
      c -> xs
    }
    val answer = run(db.statements(m).insert, params.result(), f => mapWriteError(m, root, f))
    applyAnswer(m, root, answer.head)
    val snap = new RootSnapshot(m.columns.map(c => c.column -> c.read(root)).toMap, mutable.LinkedHashMap.empty)
    for (c, xs) <- elements do
      val e = c.element
      snap.collections(c.name) = loadedState(root, c, xs.zipWithIndex.map((x, i) => new ElementSnapshot(e.idOf(x), i, e.written.map(col => col.column -> col.read(x)).toMap)))
    commitSnapshot(root, null, -1L, snap)
    if !identity.contains((m.table, m.idOf(root))) then remember(m, root)
    true

  private def update(m: EntityMapping, root: Root, snap: RootSnapshot): Boolean =
    for (name, st) <- snap.collections if !st.loaded && st.writtenWhileUnloaded do
      throw new NotLoaded(s"${m.descriptor.name}.$name of ${root.id.get}", "it was written before it was loaded; load it first (XR-O2 stand-in)")
    val changed  = m.written.filter(c => c.read(root) != snap.columns(c.column))
    val expected = root.version.get
    val params   = Vector.newBuilder[String]
    params += Json.Arr.of(obj(Seq(m.id.column -> m.id.read(root), "expected" -> Json.Num(expected),
      "m" -> obj(changed.map(_.column -> Json.True))) ++ m.written.map(c => c.column -> c.read(root)))).render
    var childChanges = false
    val newStates = mutable.LinkedHashMap.empty[String, CollectionState]
    for c <- m.collections do
      val st = snap.collections(c.name)
      if !st.loaded then
        params += "[]"; params += "[]"; params += "[]"   // unloaded: not part of the diff (4.3)
        newStates(c.name) = st
      else
        val e       = c.element
        val before  = st.elements.map(x => x.id -> x).toMap
        val current = c.holder(root).snapshot
        val nowIds  = current.map(e.idOf).toSet
        val deleted = st.elements.filterNot(x => nowIds.contains(x.id)).map(x => Json.Str(x.id.toString))
        val updated = Vector.newBuilder[Json]
        val created = Vector.newBuilder[Json]
        for (x, i) <- current.zipWithIndex do
          before.get(e.idOf(x)) match
            case None => created += elementJson(e, x, i, None)
            case Some(old) =>
              val cols = e.written.filter(col => col.read(x) != old.columns(col.column)).map(_.column)
              val mask = if old.position != i then cols :+ "position" else cols
              if mask.nonEmpty then updated += elementJson(e, x, i, Some(mask))
        val (u, n) = (updated.result(), created.result())
        if deleted.nonEmpty || u.nonEmpty || n.nonEmpty then childChanges = true
        params += Json.Arr(deleted).render; params += Json.Arr(u).render; params += Json.Arr(n).render
        newStates(c.name) = loadedState(root, c, current.zipWithIndex.map((x, i) =>
          new ElementSnapshot(e.idOf(x), i, e.written.map(col => col.column -> col.read(x)).toMap)))
    if changed.isEmpty && !childChanges && expected == version(snap, m) then return false
    val answer = run(db.statements(m).update, params.result(), f => mapWriteError(m, root, f))
    if answer.isEmpty || answer.head == null then
      throw new StaleAggregate(m.descriptor.name, root.id.get, expected, "another writer saved it, or it was deleted")
    val oldVersion = root.version.get
    applyAnswer(m, root, answer.head)
    val fresh = new RootSnapshot(m.columns.map(c => c.column -> c.read(root)).toMap, newStates)
    commitSnapshot(root, snap, oldVersion, fresh)
    true

  private def applyAnswer(m: EntityMapping, root: Root, answer: String | Null): Unit =
    val values = Json.parse(answer.nn).asInstanceOf[Json.Arr].elements
    root.version.set(m.version.get.codec.decode(values(0), binder).asInstanceOf[Long])
    for (c, i) <- m.generated.zipWithIndex do c.write(root, c.codec.decode(values(i + 1), binder))

  /** Inside a transaction the new snapshot and version are provisional and are put back on rollback (4.3 step 5). */
  private def commitSnapshot(root: Root, before: RootSnapshot | Null, oldVersion: Long, after: RootSnapshot): Unit =
    root.ormSnapshot = after
    if pinned != null then
      provisional += { () =>
        root.ormSnapshot = before
        root.version.set(oldVersion)
        if before != null then
          for (name, st) <- before.collections do holders.put(st.mapping.holder(root), (root, st))
      }

  private def mapWriteError(m: EntityMapping, root: Root, f: SqlFailure): Throwable = f.sqlState match
    case "22004" => new AggregateDamaged(m.descriptor.name, Some(root.id.get), f)
    case _       => defaultError(f)

  // ---- deleting (4.4) ----------------------------------------------------------------------------------------------

  def delete[T <: Root](root: T): Unit =
    checkOpen(s"delete ${root.id.get}")
    val m = mappingOf(root)
    val rows = run(db.statements(m).delete, Seq(root.id.get.toString, root.version.get.toString), f =>
      if f.sqlState == "23503" then new StillReferenced(f.constraint.getOrElse("?"), f) else defaultError(f))
    if rows.isEmpty then throw new StaleAggregate(m.descriptor.name, root.id.get, root.version.get, "another writer saved or deleted it")
    identity.remove((m.table, root.id.get))
    byMapping.get(m.table).foreach(_ -= root)
    val before = snapshotOf(root)
    root.ormSnapshot = null
    if pinned != null then provisional += { () =>
      root.ormSnapshot = before
      identity((m.table, root.id.get)) = root
    }

  // ---- transactions (4.5) ------------------------------------------------------------------------------------------

  /** Pins one connection from `BEGIN` to `COMMIT` or `ROLLBACK`; a failed statement makes the transaction
    * rollback-only. Nested calls join the outer transaction.
    */
  def transaction[A](body: => A): A =
    if pinned != null then body
    else
      checkOpen("transaction")
      val c      = db.source.lease()
      var broken = false
      c.begin()
      pinned = c
      rollbackOnly = false
      provisional.clear()
      try
        val result = body
        if rollbackOnly then throw new IllegalStateException("a statement of this transaction failed; it was rolled back (4.5)")
        try c.commit()
        catch
          case f: SqlFailure if f.lostDuringCommit =>
            broken = true
            throw new CommitUnknown(f)
        provisional.clear()
        result
      catch
        case t: Throwable =>
          if !broken then
            try c.rollback()
            catch case _: Throwable => broken = true
          provisional.reverseIterator.foreach(_())
          provisional.clear()
          throw t
      finally
        pinned = null
        c.release(broken)

  // ---- end ---------------------------------------------------------------------------------------------------------

  /** Writes nothing (4.1 rule 2). Afterwards an unloaded collection or reference fails with `NotLoaded`. */
  def close(): Unit =
    closed = true
    holders.forEach((_, v) => { val s = v._2.subscription; if s != null then s.close() })

  def isClosed: Boolean = closed

object Session:
  /** The session in scope: `summon[Session]`. */
  def current(using s: Session): Session = s
