package com.anjunar.scalaee.orm

import com.anjunar.scalaee.json.{Json, JsonSyntaxException}
import com.anjunar.scalaee.orm.core.{Compiled, EntityMapping}
import com.anjunar.scalaee.property.Property
import com.anjunar.scalaee.property.path.PathCapture
import com.anjunar.scalaee.reflection.TypeToken

/** What every query form shares: the session, the root (slot 0), joined sources (slots 1 …), conditions, order, limits. */
private[orm] final case class QueryBase(
    session: Session,
    mapping: EntityMapping,
    extra: Vector[EntityMapping],
    preds: Vector[Pred],
    sorts: Vector[Sort],
    lim: Option[Int],
    off: Option[Int],
    distinct: Vector[Expr[?]] = Vector.empty,
    lock: Option[LockWait] = None,
    having: Vector[Pred] = Vector.empty,
    shared: Boolean = false
):
  def compiler = session.compilerOf(mapping)

  /** A projection's statement and its expressions' codecs; with `having` conditions on the groups (1.1, WP15). */
  def projected(select: Expr[?], groups: Vector[Expr[?]], sorts2: Vector[Sort]): (Compiled, Vector[Option[core.Codec]]) =
    if having.isEmpty then compiler.projection(select, preds, groups, sorts ++ sorts2, lim, off, extra)
    else compiler.projectionHaving(select, preds, groups, having, sorts ++ sorts2, lim, off, extra)

  /** The rows of a projection, decoded by the expressions' codecs. */
  def project[R](select: Expr[R], groups: Vector[Expr[?]], sorts2: Vector[Sort]): Vector[R] =
    val (c, codecs) = projected(select, groups, sorts2)
    val tuple = select.isInstanceOf[Expr.Tuple[?]]
    session.queryRows(c).map { values =>
      val decoded = values.zip(codecs).map((j, codec) => session.decode(j, codec))
      if tuple then scala.Tuple.fromArray(decoded.toArray.asInstanceOf[Array[Object]]).asInstanceOf[R]
      else decoded.head.asInstanceOf[R]
    }

/** A query for whole roots (docs/ARCHITECTURE.md 7.3): immutable, each clause a new query. Its lambdas are capture
  * entry points (7.1): `s.query[Order].where(o => o.status === OrderStatus.Open).orderBy(o => o.createdAt.desc).list`.
  * Building it touches no entity and sends nothing; `list`, `one`, `option`, `count`, `exists` and `page` send one
  * statement each. The roots come into the session's identity map like `find`'s; their collections load on access.
  */
final class Query[T <: Root] private[orm] (private[orm] val base: QueryBase):
  inline def where(inline body: T => Pred): Query[T]  = withPred(PathCapture.rooted1[T, Pred](body))
  inline def orderBy(inline body: T => Sort): Query[T] = withSort(PathCapture.rooted1[T, Sort](body))

  /** One root per distinct value (1.1, D3): `distinctOn(o => o.customer.col)` keeps of each group the first in the query's
    * order and answers them ordered by the expression, then that order. PostgreSQL's `distinct on`; elsewhere
    * `row_number()`. `count` counts the groups; `page` refuses it.
    */
  inline def distinctOn(inline body: T => Expr[?]): Query[T] = withDistinct(PathCapture.rooted1[T, Expr[?]](body))

  /** A projection: rows of the selected expressions instead of roots (7.3). */
  inline def select[R](inline body: T => Expr[R]): Projection[T, R] = project(PathCapture.rooted1[T, Expr[R]](body))

  /** An explicit inner join along a reference (7.1): pairs of a root and the root it points at. */
  inline def join[B <: Root](inline body: T => Property[Ref[B]])(using tb: TypeToken[B]): Query2[T, B] =
    joinOn[B](Pred.Cmp(PathCapture.rooted1[T, Expr[Ref[B]]](a => body(a).col), "=", Expr.Key[Ref[B]](1)))

  /** An inner join of another root on any condition, a self-join included: `joinWhere[Order]((a, b) => …)`. */
  inline def joinWhere[B <: Root](inline body: (T, B) => Pred)(using tb: TypeToken[B]): Query2[T, B] =
    joinOn[B](PathCapture.rooted2[T, B, Pred](body))

  def joinOn[B <: Root](cond: Pred)(using tb: TypeToken[B]): Query2[T, B] =
    new Query2[T, B](base.copy(extra = base.extra :+ base.session.mappingFor[B], preds = base.preds :+ cond))

  def project[R](e: Expr[R]): Projection[T, R] = new Projection[T, R](base, e, Vector.empty, Vector.empty)
  def withPred(p: Pred): Query[T] = new Query(base.copy(preds = base.preds :+ p))
  def withSort(s: Sort): Query[T] = new Query(base.copy(sorts = base.sorts :+ s))
  def withDistinct(e: Expr[?]): Query[T] = new Query(base.copy(distinct = base.distinct :+ e))
  def limit(n: Int): Query[T]     = new Query(base.copy(lim = Some(n)))
  def offset(n: Int): Query[T]    = new Query(base.copy(off = Some(n)))

  /** A locking query (1.1, WP15; 4.5): the matching root rows are locked as `wait` says, in a transaction that may
    * write, with any `where`, `orderBy`, `limit` and `offset`; then the roots are loaded. The lock is on the root rows
    * only ([[LockWait]]). `list`, `one`, `option` and `exists` lock; `count`, `page` and `distinctOn` refuse it.
    */
  def lock(wait: LockWait): Query[T] = new Query(base.copy(lock = Some(wait)))
  /** `lock(LockWait.Wait)`: `for no key update`, waiting for other holders. */
  def forUpdate: Query[T]  = new Query(base.copy(lock = Some(base.lock.getOrElse(LockWait.Wait)), shared = false))
  /** A shared lock (1.1, WP15, D-S5; JPA's `PESSIMISTIC_READ`): `for share`, so that no other transaction changes or
    * deletes the roots until this one ends, while others may share it; with `noWait`, `skipLocked` or `lockTimeout`
    * as any lock. SQLite's write transaction is the lock, as for `forUpdate`.
    */
  def forShare: Query[T]   = new Query(base.copy(lock = Some(base.lock.getOrElse(LockWait.Wait)), shared = true))
  /** `lock(LockWait.SkipLocked)`: rows other transactions hold are left out, as a queue's workers take work. */
  def skipLocked: Query[T] = lock(LockWait.SkipLocked)
  /** `lock(LockWait.NoWait)`: `LockNotAvailable` at once where another transaction holds a row. */
  def noWait: Query[T]     = lock(LockWait.NoWait)
  /** `lock(LockWait.Timeout(limit))`: waits at most `limit`, then `LockNotAvailable`. */
  def lockTimeout(limit: scala.concurrent.duration.FiniteDuration): Query[T] = lock(LockWait.Timeout(limit))

  /** The ids of the roots this query matches, as a subquery of another query's condition (1.1, WP15, D-S5):
    * `s.query[Order].where(_.id isIn s.query[Order].where(…).ids)`. Its order, limit and lock do not apply.
    */
  def ids: SubQuery[java.util.UUID] = subquery
  /** The same as references to the roots: `o.customer isIn s.query[Customer].where(…).asRefs`. */
  def asRefs: SubQuery[Ref[T]] = subquery
  private def subquery[V]: SubQuery[V] =
    if base.lim.isDefined || base.off.isDefined then throw new UnsupportedOperationException("a subquery without limit or offset (7.3)")
    new SubQuery[V](base.mapping.descriptor, base.preds)
  /** The statement `list` sends, for logs and tests; for a locking query the locking one. */
  def compiled: Compiled =
    if base.lock.isDefined then
      if base.distinct.nonEmpty then throw new UnsupportedOperationException("a locking distinctOn query: PostgreSQL locks no rows of a distinct selection")
      base.compiler.lockedIds(base.preds, base.sorts, base.lim, base.off, base.lock.get, base.shared)
    else if base.distinct.nonEmpty then
      base.compiler.distinctRoots(base.session.rootRow(base.mapping, "r"), base.distinct, base.preds, base.sorts, base.lim, base.off)
    else base.compiler.roots(base.session.rootRow(base.mapping, "r"), base.preds, base.sorts, base.lim, base.off)

  def list: Vector[T] = base.lock match
    case Some(w) => base.session.lockedRoots(base.mapping, compiled, w).asInstanceOf[Vector[T]]
    case None    => base.session.queryRoots(base.mapping, compiled).asInstanceOf[Vector[T]]

  /** Exactly one root, or `NotFound`; more than one is an `IllegalStateException`. */
  def one: T = option.getOrElse(throw new NotFound(base.mapping.descriptor.name, null))

  def option: Option[T] =
    val found = limit(2).list
    if found.size > 1 then throw new IllegalStateException(s"the query found more than one ${base.mapping.descriptor.name}")
    found.headOption

  def count: Long =
    if base.lock.isDefined then throw new UnsupportedOperationException("count of a locking query: it locks no rows; list them")
    base.session.queryCount(if base.distinct.nonEmpty then base.compiler.distinctCount(base.distinct, base.preds) else base.compiler.count(base.preds))
  def exists: Boolean = limit(1).list.nonEmpty

  /** A page by keyset (7.3): `size` roots after the cursor, in the query's order with the id as the last key. The next
    * page's cursor is `None` on the last page. A cursor is opaque text, valid for the same order; one that no page of
    * this query gave is an `IllegalArgumentException`, which a web application answers with 400.
    */
  def page(size: Int, after: Option[String] = None): Page[T] =
    if base.lock.isDefined then throw new UnsupportedOperationException("page of a locking query: use limit and orderBy")
    if base.distinct.nonEmpty then throw new UnsupportedOperationException("page of a distinctOn query: its order starts with the distinct expressions, which keyset paging does not take")
    val keys  = after.map(Cursor.keys)
    val c     = base.compiler.page(base.session.rootRow(base.mapping, "r"), base.preds, base.sorts, size + 1, keys)
    val rows  =
      try base.session.queryPage(base.mapping, c)
      catch
        // a key that is no value of its column's type: text, a date or a number the database cannot read
        case e: DatabaseError if after.isDefined && Cursor.notAValue(e.sqlState) =>
          throw new IllegalArgumentException("the cursor belongs to another order", e)
    val items = rows.take(size).map(_._1.asInstanceOf[T])
    val next  = if rows.size > size then Some(Json.Arr(rows(size - 1)._2).render) else None
    new Page(items, next)

/** A page's cursor as the client sends it back: anything, until it is looked at. */
private[orm] object Cursor:
  /** The order's values in it: an array of plain values, no nulls, as the keys of a keyset page are. */
  def keys(text: String): Vector[Json] =
    val json =
      try Json.parse(text)
      catch case e: JsonSyntaxException => throw new IllegalArgumentException("not a page's cursor", e)
    json match
      case Json.Arr(es) if es.forall { case _: Json.Str | _: Json.Num | _: Json.Bool => true; case _ => false } => es
      case _ => throw new IllegalArgumentException("not a page's cursor")

  /** SQLSTATE: text that is no value of the type, a date's format, a date or a number out of its range. */
  private val NotAValue = Set("22P02", "22007", "22008", "22003")

  def notAValue(sqlState: String): Boolean = NotAValue(sqlState)

/** One page of a keyset query; `next` is the cursor of the following page. */
final class Page[T](val items: Vector[T], val next: Option[String])

/** Two sources joined (7.1): lambdas take both, `(o, c) => …`; slot 0 is the root, slot 1 the joined root. */
final class Query2[A <: Root, B <: Root] private[orm] (private[orm] val base: QueryBase):
  inline def where(inline body: (A, B) => Pred): Query2[A, B]  = withPred(PathCapture.rooted2[A, B, Pred](body))
  inline def orderBy(inline body: (A, B) => Sort): Query2[A, B] = withSort(PathCapture.rooted2[A, B, Sort](body))
  inline def select[R](inline body: (A, B) => Expr[R]): Projection2[A, B, R] =
    project(PathCapture.rooted2[A, B, Expr[R]](body))

  def project[R](e: Expr[R]): Projection2[A, B, R] = new Projection2[A, B, R](base, e, Vector.empty, Vector.empty)
  def withPred(p: Pred): Query2[A, B] = new Query2(base.copy(preds = base.preds :+ p))
  def withSort(s: Sort): Query2[A, B] = new Query2(base.copy(sorts = base.sorts :+ s))
  def limit(n: Int): Query2[A, B]     = new Query2(base.copy(lim = Some(n)))
  def offset(n: Int): Query2[A, B]    = new Query2(base.copy(off = Some(n)))

  def compiled: Compiled =
    val s   = base.session
    val row = base.compiler.pairRow(s.rootRow(base.mapping, "r"), s.rootRow(base.extra(0), "s1"))
    base.compiler.roots(row, base.preds, base.sorts, base.lim, base.off, base.extra)

  /** The pairs; both sides come into the identity map. */
  def list: Vector[(A, B)] = base.session.queryPairs(base.mapping, base.extra(0), compiled).asInstanceOf[Vector[(A, B)]]

  def count: Long = base.session.queryCount(base.compiler.count(base.preds, base.extra))

/** Rows of expressions (7.3): `s.query[Order].select(o => tuple(o.status.col, count)).groupBy(o => o.status.col).list`. */
final class Projection[T <: Root, R] private[orm] (base: QueryBase, select: Expr[R], groups: Vector[Expr[?]], sorts: Vector[Sort]):
  inline def groupBy(inline body: T => Expr[?]): Projection[T, R] = withGroup(PathCapture.rooted1[T, Expr[?]](body))
  inline def orderBy(inline body: T => Sort): Projection[T, R]    = withSort(PathCapture.rooted1[T, Sort](body))
  /** A condition on the groups (1.1, WP15), aggregates included: `.groupBy(o => o.status.col).having(_ => count > 1L)`. */
  inline def having(inline body: T => Pred): Projection[T, R]     = withHaving(PathCapture.rooted1[T, Pred](body))

  def withHaving(p: Pred): Projection[T, R]   = new Projection(base.copy(having = base.having :+ p), select, groups, sorts)
  def withGroup(e: Expr[?]): Projection[T, R] = new Projection(base, select, groups :+ e, sorts)
  def withSort(s: Sort): Projection[T, R]     = new Projection(base, select, groups, sorts :+ s)
  def limit(n: Int): Projection[T, R]         = new Projection(base.copy(lim = Some(n)), select, groups, sorts)
  def offset(n: Int): Projection[T, R]        = new Projection(base.copy(off = Some(n)), select, groups, sorts)
  def compiled: Compiled                      = base.projected(select, groups, sorts)._1
  def list: Vector[R]                         = base.project(select, groups, sorts)

/** Rows of expressions over two joined sources. */
final class Projection2[A <: Root, B <: Root, R] private[orm] (base: QueryBase, select: Expr[R], groups: Vector[Expr[?]], sorts: Vector[Sort]):
  inline def groupBy(inline body: (A, B) => Expr[?]): Projection2[A, B, R] = withGroup(PathCapture.rooted2[A, B, Expr[?]](body))
  inline def orderBy(inline body: (A, B) => Sort): Projection2[A, B, R]    = withSort(PathCapture.rooted2[A, B, Sort](body))
  /** A condition on the groups (1.1, WP15). */
  inline def having(inline body: (A, B) => Pred): Projection2[A, B, R]     = withHaving(PathCapture.rooted2[A, B, Pred](body))

  def withHaving(p: Pred): Projection2[A, B, R]   = new Projection2(base.copy(having = base.having :+ p), select, groups, sorts)
  def withGroup(e: Expr[?]): Projection2[A, B, R] = new Projection2(base, select, groups :+ e, sorts)
  def withSort(s: Sort): Projection2[A, B, R]     = new Projection2(base, select, groups, sorts :+ s)
  def limit(n: Int): Projection2[A, B, R]         = new Projection2(base.copy(lim = Some(n)), select, groups, sorts)
  def compiled: Compiled                          = base.projected(select, groups, sorts)._1
  def list: Vector[R]                             = base.project(select, groups, sorts)

/** A bulk update of a root table (7.3): `s.update[Order].set(o => o.status := Paid).where(o => …).execute()`. The
  * version of every changed row is bumped, so an instance loaded before writes nothing over it: its save is stale.
  */
final class Update[T <: Root] private[orm] (
    private[orm] val session: Session,
    private[orm] val mapping: EntityMapping,
    private[orm] val assigns: Vector[Assign],
    private[orm] val preds: Vector[Pred]
):
  inline def set(inline body: T => Assign): Update[T] = withAssign(PathCapture.rooted1[T, Assign](body))
  inline def where(inline body: T => Pred): Update[T] = withPred(PathCapture.rooted1[T, Pred](body))

  def withAssign(a: Assign): Update[T] = new Update(session, mapping, assigns :+ a, preds)
  def withPred(p: Pred): Update[T]     = new Update(session, mapping, assigns, preds :+ p)

  def compiled: Compiled = session.compilerOf(mapping).update(assigns, preds)

  /** Runs it; answers how many roots it changed. */
  def execute(): Int =
    session.checkWritable("update")
    val changed = session.queryCount(compiled).toInt
    session.wrote(_.table(mapping.base.table))
    changed

/** The elements of a root's owned collection (1.1, WP15, D-S5; F-UP12): `s.elements[User, EMail](_.emails)`. Its
  * lambdas take the root and the element: `where((u, e) => lower(e.value.col) === key)`. `list` answers each matching
  * element with its root, both loaded as the session loads them (the element is the instance in its root's
  * collection); `set(…).execute()` and `delete()` change the element rows in bulk and raise their roots' versions, so an
  * instance loaded before writes nothing over them.
  */
final class Elements[T <: Root, E <: Entity] private[orm] (
    private[orm] val session: Session,
    private[orm] val mapping: core.EntityMapping,
    private[orm] val collection: core.CollectionMapping,
    private[orm] val preds: Vector[Pred],
    private[orm] val sorts: Vector[Sort],
    private[orm] val assigns: Vector[Assign],
    private[orm] val lim: Option[Int],
    private[orm] val off: Option[Int]
):
  inline def where(inline body: (T, E) => Pred): Elements[T, E]   = withPred(PathCapture.rooted2[T, E, Pred](body))
  inline def orderBy(inline body: (T, E) => Sort): Elements[T, E] = withSort(PathCapture.rooted2[T, E, Sort](body))
  inline def set(inline body: (T, E) => Assign): Elements[T, E]   = withAssign(PathCapture.rooted2[T, E, Assign](body))

  private def copy(preds: Vector[Pred] = preds, sorts: Vector[Sort] = sorts, assigns: Vector[Assign] = assigns,
                   lim: Option[Int] = lim, off: Option[Int] = off): Elements[T, E] =
    new Elements(session, mapping, collection, preds, sorts, assigns, lim, off)
  def withPred(p: Pred): Elements[T, E]     = copy(preds = preds :+ p)
  def withSort(s: Sort): Elements[T, E]     = copy(sorts = sorts :+ s)
  def withAssign(a: Assign): Elements[T, E] = copy(assigns = assigns :+ a)
  def limit(n: Int): Elements[T, E]         = copy(lim = Some(n))
  def offset(n: Int): Elements[T, E]        = copy(off = Some(n))

  /** Each matching element with its root, in the order asked, then by root and element id. */
  def list: Vector[(T, E)] = session.elementList(this).asInstanceOf[Vector[(T, E)]]
  /** Runs the assignments on the matching elements; answers how many elements it changed. */
  def execute(): Int = session.elementWrite(collection.path, session.compilerOf(mapping).elementUpdate(collection, assigns, preds))
  /** Deletes the matching elements of an owned set with what they own; answers how many. */
  def delete(): Int = session.elementWrite(collection.path, session.compilerOf(mapping).elementDelete(collection, preds))