package com.anjunar.scalaee.orm

import scala.annotation.targetName

import com.anjunar.scalaee.property.{ListProperty, Property, SetProperty}
import com.anjunar.scalaee.property.path.{Captured, PathCapture, PathScope, PathStep, PropertyPath}

// The query language's expressions (docs/ARCHITECTURE.md 7). A query's lambdas are entry points of Property's capture
// protocol (7.1): their entity parameter is never an object, only the root of paths, and the operators below take
// paths, not values. Building a query constructs no entity and calls no getter of one.

/** A value expression of type `V`: a captured path, a bound value, an aggregate, a function, a tuple. */
sealed trait Expr[V]:
  def ===(v: V): Pred       = Pred.Cmp(this, "=", Expr.Value(v))
  def =!=(v: V): Pred       = Pred.Cmp(this, "<>", Expr.Value(v))
  def <(v: V): Pred         = Pred.Cmp(this, "<", Expr.Value(v))
  def <=(v: V): Pred        = Pred.Cmp(this, "<=", Expr.Value(v))
  def >(v: V): Pred         = Pred.Cmp(this, ">", Expr.Value(v))
  def >=(v: V): Pred        = Pred.Cmp(this, ">=", Expr.Value(v))
  def ===(e: Expr[V]): Pred = Pred.Cmp(this, "=", e)
  def =!=(e: Expr[V]): Pred = Pred.Cmp(this, "<>", e)
  def <(e: Expr[V]): Pred   = Pred.Cmp(this, "<", e)
  def <=(e: Expr[V]): Pred  = Pred.Cmp(this, "<=", e)
  def >(e: Expr[V]): Pred   = Pred.Cmp(this, ">", e)
  def >=(e: Expr[V]): Pred  = Pred.Cmp(this, ">=", e)
  def isNull: Pred          = Pred.IsNull(this, negated = false)
  def isNotNull: Pred       = Pred.IsNull(this, negated = true)
  def isIn(vs: Iterable[V]): Pred = Pred.In(this, vs.toVector)
  /** Among the values another root's query answers (1.1, WP15, D-S5): `o.customer.col isIn s.query[Customer].where(…).asRefs`. */
  def isIn(sub: SubQuery[V]): Pred = Pred.InSub(this, sub)
  def asc: Sort             = Sort(this, ascending = true)
  def desc: Sort            = Sort(this, ascending = false)
  /** Arithmetic on a number (1.1, WP15, D-S5), for bulk updates and projections: `o.stock.col - 1`. */
  def +(v: V): Expr[V]       = Expr.Op("+", this, Expr.Value(v))
  def -(v: V): Expr[V]       = Expr.Op("-", this, Expr.Value(v))
  def *(v: V): Expr[V]       = Expr.Op("*", this, Expr.Value(v))
  def /(v: V): Expr[V]       = Expr.Op("/", this, Expr.Value(v))
  def +(e: Expr[V]): Expr[V] = Expr.Op("+", this, e)
  def -(e: Expr[V]): Expr[V] = Expr.Op("-", this, e)
  def *(e: Expr[V]): Expr[V] = Expr.Op("*", this, e)
  def /(e: Expr[V]): Expr[V] = Expr.Op("/", this, e)

object Expr:
  /** A path captured at the query's entity: a column, after references and owned entities on the way (7.2). */
  final case class Path[V](captured: Captured[V]) extends Expr[V]
  /** A bound parameter, typed by the expression it is compared with. */
  final case class Value[V](value: V) extends Expr[V]
  /** `count(*)`, `count(distinct e)`, `min`, `max`, `sum`, `avg`. */
  final case class Aggregate[V](function: String, argument: Option[Expr[?]], distinct: Boolean) extends Expr[V]
  /** A PostgreSQL function of the given result type (7.3), e.g. `lower`. */
  final case class Function[V](name: String, arguments: Vector[Expr[?]], sqlType: String) extends Expr[V]
  /** The id of the query's source at `slot` (0 the root, 1 a joined source): the target of a join (7.1). */
  final case class Key[V](slot: Int) extends Expr[V]
  /** A `sql"…"` fragment of the given SQL result type (7.3); in it `r` is the root, `s1` a joined source. */
  final case class Raw[V](fragment: Fragment, sqlType: String) extends Expr[V]
  /** A localized member (8.2) in exactly one locale, without the fallback chain (1.1, WP2): `locale`, or the session's
    * own where `None`. Built by `p.in("fr")` and `p.exact`; NULL where the member has no value there.
    */
  final case class InLocale[V](path: Path[V], locale: Option[String]) extends Expr[V]
  /** Several expressions as one tuple-typed result (`tuple(a, b)`). */
  final case class Tuple[V](items: Vector[Expr[?]]) extends Expr[V]
  /** A window function (7.3, 1.1): `function(arguments) over (partition by … order by …)`, in a projection. Built by
    * `rowNumber`, `rank`, `denseRank`, `lag` and `lead`, then `partitionBy` and `orderBy`:
    * `rowNumber.partitionBy(o.status.col).orderBy(o.createdAt.desc)`. PostgreSQL and SQLite (from 3.25) alike.
    */
  final case class Window[V](function: String, arguments: Vector[Expr[?]], partition: Vector[Expr[?]], order: Vector[Sort])
      extends Expr[V]:
    def partitionBy(es: Expr[?]*): Window[V] = copy(partition = partition ++ es)
    def orderBy(ss: Sort*): Window[V]        = copy(order = order ++ ss)
  /** `l op r` for `+`, `-`, `*`, `/` (1.1, WP15): typed by the side with a column. */
  final case class Op[V](op: String, l: Expr[?], r: Expr[?]) extends Expr[V]
  /** The first of `items` that is not NULL (1.1, WP15): built by `coalesce`. Typed by the first item's column. */
  final case class Coalesce[V](items: Vector[Expr[?]]) extends Expr[V]
  /** `e` as a value of the SQL type `sqlType` (1.1, WP15), the mapping's PostgreSQL name: built by `cast`. */
  final case class Cast[V](e: Expr[?], sqlType: String) extends Expr[V]
  /** Texts joined with `||` (1.1, WP15): built by `concat`; NULL where one of them is NULL. */
  final case class Concat(items: Vector[Expr[?]]) extends Expr[String]
  /** The number of elements of a value array (`SetProperty`/`ListProperty` of values, 3.4; 1.1, WP15); 0 for none. */
  final case class Cardinality(array: Expr[?]) extends Expr[Int]
  /** `case when … then … else … end` (1.1, WP15): built by `when(p, e)`, continued by `when`, closed by `otherwise`;
    * NULL where no branch holds and there is no `otherwise`. Typed by the first branch with a column.
    */
  final case class Case[V](branches: Vector[(Pred, Expr[?])], fallback: Option[Expr[?]]) extends Expr[V]:
    /** One more branch: an expression or a value. */
    def when(p: Pred, x: V | Expr[V]): Case[V] = copy(branches = branches :+ (p -> Case.of(x)))
    /** The value where no branch holds: an expression or a value. */
    def otherwise(x: V | Expr[V]): Case[V]     = copy(fallback = Some(Case.of(x)))
  object Case:
    private[orm] def of(x: Any): Expr[?] = x match
      case e: Expr[?] => e
      case v          => Value(v)

/** A condition. Combined with `&&`, `||` and `!`. */
sealed trait Pred:
  def &&(other: Pred): Pred = Pred.And(this, other)
  def ||(other: Pred): Pred = Pred.Or(this, other)
  def unary_! : Pred        = Pred.Not(this)

object Pred:
  final case class Cmp(left: Expr[?], op: String, right: Expr[?]) extends Pred
  final case class Like(e: Expr[String], pattern: String, caseInsensitive: Boolean) extends Pred
  final case class IsNull(e: Expr[?], negated: Boolean) extends Pred
  final case class In(e: Expr[?], values: Vector[Any]) extends Pred
  final case class And(a: Pred, b: Pred) extends Pred
  final case class Or(a: Pred, b: Pred) extends Pred
  final case class Not(p: Pred) extends Pred
  /** A `sql"…"` condition (7.3): `r` is the root's alias, `s1` a joined source's; arguments are bound parameters. */
  final case class Raw(fragment: Fragment) extends Pred
  /** Some element of the owned collections the predicate's paths walk through (`each`) fulfils it (7.2, 7.3). */
  final case class Exists(p: Pred) extends Pred
  /** A value array (3.4) holds `value` (1.1, WP15): built by `holds`. */
  final case class Holds(array: Expr[?], value: Any) extends Pred
  /** The entity at `entity`'s path is one of `types` or a subclass of one (3.5; 1.1, WP15): built by `isA`. */
  final case class TypeIs(entity: Expr[?], types: Vector[com.anjunar.scalaee.reflection.ClassDescriptor[?]]) extends Pred
  /** The entity at `entity`'s path is a `variant` and `condition`, captured at the variant, holds (1.1, WP15): `as`. */
  final case class AsVariant(entity: Expr[?], variant: com.anjunar.scalaee.reflection.ClassDescriptor[?], condition: Pred) extends Pred
  /** `e` is among the ids another root's query answers (1.1, WP15, D-S5): built by `isIn(query.ids)`. */
  final case class InSub(e: Expr[?], sub: SubQuery[?]) extends Pred

/** An order key. */
final case class Sort(e: Expr[?], ascending: Boolean)

/** One assignment of a bulk update (7.3): a value, or since 1.1 (WP15, D-S5) an expression over the row's columns,
  * `set(o => o.stock := o.stock.col - 1)`.
  */
final case class Assign(target: Expr.Path[?], value: Any)

/** The ids of another root's query, as a subquery of a condition (1.1, WP15, D-S5): `Query.ids` (as `UUID`s) or
  * `Query.asRefs` (as references to the roots), compared with `isIn`. Uncorrelated: the subquery names none of the outer
  * query's sources.
  */
final class SubQuery[V] private[orm] (private[orm] val root: com.anjunar.scalaee.reflection.ClassDescriptor[?],
                                      private[orm] val preds: Vector[Pred])

/** Paths from members' names (1.1, WP15, D-S5), for code that builds conditions at run time, as the stack's search
  * providers do: `query.withPred(Paths.named[User, String]("nickName").like("%a%"))`. The names are members of the
  * root, then of embedded classes or owned to-one entities on the way; an unknown name fails when the query compiles.
  * A named path may sit beside the lambda's paths of one clause.
  */
object Paths:
  /** The scope of every named path: no lambda's, so the compiler takes it at the query's root. */
  val scope: PathScope = new PathScope
  def named[T, V](members: String*)(using t: com.anjunar.scalaee.reflection.TypeToken[T]): Expr[V] =
    if members.isEmpty then throw new IllegalArgumentException("a named path needs at least one member")
    Expr.Path(Captured(scope, 0, PropertyPath.fromSteps[T](t, members.map(PathStep.Member(_))*).asInstanceOf[PropertyPath[?, V]]))

/** `like` and `ilike` on a text expression (1.1, WP15): a named path, `lower(…)`, `concat(…)`. */
extension (e: Expr[String])
  infix def like(pattern: String): Pred  = Pred.Like(e, pattern, caseInsensitive = false)
  infix def ilike(pattern: String): Pred = Pred.Like(e, pattern, caseInsensitive = true)
// The path markers, so that one import of this package serves a query: `o.lines.each.quantity` (7.2).
export com.anjunar.scalaee.property.path.{each, eachKey, eachValue}

// ---- operators on the entity's properties: each captures its path (7.1) ------------------------------------------

extension [T](inline p: Property[T])
  inline def ===(v: T): Pred      = Pred.Cmp(Expr.Path(PathCapture.path[T](p)), "=", Expr.Value(v))
  inline def =!=(v: T): Pred      = Pred.Cmp(Expr.Path(PathCapture.path[T](p)), "<>", Expr.Value(v))
  inline def <(v: T): Pred        = Pred.Cmp(Expr.Path(PathCapture.path[T](p)), "<", Expr.Value(v))
  inline def <=(v: T): Pred       = Pred.Cmp(Expr.Path(PathCapture.path[T](p)), "<=", Expr.Value(v))
  inline def >(v: T): Pred        = Pred.Cmp(Expr.Path(PathCapture.path[T](p)), ">", Expr.Value(v))
  inline def >=(v: T): Pred       = Pred.Cmp(Expr.Path(PathCapture.path[T](p)), ">=", Expr.Value(v))
  inline def isIn(vs: Iterable[T]): Pred = Pred.In(Expr.Path(PathCapture.path[T](p)), vs.toVector)
  /** The path as a typed expression, for projections, grouping and comparisons between columns (7.1). */
  inline def col: Expr[T]         = Expr.Path(PathCapture.path[T](p))
  inline def asc: Sort            = Sort(Expr.Path(PathCapture.path[T](p)), ascending = true)
  inline def desc: Sort           = Sort(Expr.Path(PathCapture.path[T](p)), ascending = false)
  /** An assignment of a bulk update. */
  inline def :=(v: T): Assign     = Assign(Expr.Path(PathCapture.path[T](p)), v)
  /** An assignment from an expression over the row (1.1, WP15): `o.stock := o.stock.col - 1`. */
  inline def :=(e: Expr[T]): Assign = Assign(Expr.Path(PathCapture.path[T](p)), e)
  /** Among the values another root's query answers (1.1, WP15, D-S5). */
  inline def isIn(sub: SubQuery[T]): Pred = Pred.InSub(Expr.Path(PathCapture.path[T](p)), sub)
  /** A localized member in exactly `locale`, no fallback (WP2): `where(a => a.title.in("en") === "Hello")`. */
  infix inline def in(locale: String): Expr[T] = Expr.InLocale(Expr.Path(PathCapture.path[T](p)), Some(locale))
  /** A localized member in exactly the session's locale, no fallback (WP2). */
  inline def exact: Expr[T] = Expr.InLocale(Expr.Path(PathCapture.path[T](p)), None)
  /** A localized member has a value in `locale` (WP2). */
  inline def defined(locale: String): Pred = Pred.IsNull(Expr.InLocale(Expr.Path(PathCapture.path[T](p)), Some(locale)), negated = true)
  /** A localized member has no value in `locale`: the missing translations (WP2). */
  inline def missing(locale: String): Pred = Pred.IsNull(Expr.InLocale(Expr.Path(PathCapture.path[T](p)), Some(locale)), negated = false)

extension (inline p: Property[String])
  infix inline def like(pattern: String): Pred  = Pred.Like(Expr.Path(PathCapture.path[String](p)), pattern, caseInsensitive = false)
  infix inline def ilike(pattern: String): Pred = Pred.Like(Expr.Path(PathCapture.path[String](p)), pattern, caseInsensitive = true)

extension (inline p: Property[Option[String]])
  @targetName("optionLike") infix inline def like(pattern: String): Pred =
    Pred.Like(Expr.Path(PathCapture.path[Option[String]](p)).asInstanceOf[Expr[String]], pattern, caseInsensitive = false)
  @targetName("optionIlike") infix inline def ilike(pattern: String): Pred =
    Pred.Like(Expr.Path(PathCapture.path[Option[String]](p)).asInstanceOf[Expr[String]], pattern, caseInsensitive = true)

extension [T](inline p: Property[Option[T]])
  inline def isEmpty: Pred   = Pred.IsNull(Expr.Path(PathCapture.path[Option[T]](p)), negated = false)
  inline def isDefined: Pred = Pred.IsNull(Expr.Path(PathCapture.path[Option[T]](p)), negated = true)

extension [R <: Root](inline p: Property[Ref[R]])
  /** The reference points at `target` (its foreign key, no join). */
  inline def is(target: R): Pred  = Pred.Cmp(Expr.Path(PathCapture.path[Ref[R]](p)), "=", Expr.Value(Ref.of(target)))
  @targetName("refIsEmpty") inline def isEmpty: Pred     = Pred.IsNull(Expr.Path(PathCapture.path[Ref[R]](p)), negated = false)
  @targetName("refIsDefined") inline def isDefined: Pred = Pred.IsNull(Expr.Path(PathCapture.path[Ref[R]](p)), negated = true)

extension [R <: Root](inline p: SetProperty[Ref[R]])
  /** A many-to-many member holds `target` (1.1, WP11): `where(c => c.roles.includes(admin))`. `contains` and `isEmpty`
    * are the holder's own methods, so the query terms have names of their own.
    */
  inline def includes(target: R): Pred =
    Pred.Exists(Pred.Cmp(Expr.Path(PathCapture.path[Ref[R]](p.each)), "=", Expr.Value(Ref.of(target))))
  /** A many-to-many member holds the root with this id (WP11). */
  inline def includesId(id: java.util.UUID): Pred =
    Pred.Exists(Pred.Cmp(Expr.Path(PathCapture.path[Ref[R]](p.each)), "=", Expr.Value(Ref[R](id))))
  /** A many-to-many member holds a root with one of these ids (1.1, F-C4-13): one condition with the ids as one
    * parameter, `where(d => d.related.includesAnyId(ids))`, where a lambda over the ids (`ids.exists(id => …)`) is not
    * a path a query can read. No ids: false.
    */
  inline def includesAnyId(ids: Iterable[java.util.UUID]): Pred =
    Pred.Exists(Pred.In(Expr.Path(PathCapture.path[Ref[R]](p.each)), RefTerms.refs[R](ids)))
  /** A many-to-many member holds a root of each of these ids (F-C4-13): one condition per distinct id. No ids: true. */
  inline def includesAllIds(ids: Iterable[java.util.UUID]): Pred =
    RefTerms.all(Expr.Path(PathCapture.path[Ref[R]](p.each)), ids)
  /** A many-to-many member holds at least one root (WP11). */
  inline def hasAny: Pred = Pred.Exists(Pred.IsNull(Expr.Path(PathCapture.path[Ref[R]](p.each)), negated = true))
  /** A many-to-many member holds none (WP11). */
  inline def hasNone: Pred = Pred.Not(Pred.Exists(Pred.IsNull(Expr.Path(PathCapture.path[Ref[R]](p.each)), negated = true)))

extension [R <: Root](inline p: ListProperty[Ref[R]])
  /** An ordered list of references holds `target` (1.1, WP11b), at any position. */
  @targetName("listIncludes") inline def includes(target: R): Pred =
    Pred.Exists(Pred.Cmp(Expr.Path(PathCapture.path[Ref[R]](p.each)), "=", Expr.Value(Ref.of(target))))
  /** An ordered list of references holds the root with this id (WP11b). */
  @targetName("listIncludesId") inline def includesId(id: java.util.UUID): Pred =
    Pred.Exists(Pred.Cmp(Expr.Path(PathCapture.path[Ref[R]](p.each)), "=", Expr.Value(Ref[R](id))))
  /** An ordered list of references holds a root with one of these ids (F-C4-13), as the set's. No ids: false. */
  @targetName("listIncludesAnyId") inline def includesAnyId(ids: Iterable[java.util.UUID]): Pred =
    Pred.Exists(Pred.In(Expr.Path(PathCapture.path[Ref[R]](p.each)), RefTerms.refs[R](ids)))
  /** An ordered list of references holds a root of each of these ids (F-C4-13). No ids: true. */
  @targetName("listIncludesAllIds") inline def includesAllIds(ids: Iterable[java.util.UUID]): Pred =
    RefTerms.all(Expr.Path(PathCapture.path[Ref[R]](p.each)), ids)
  /** An ordered list of references is not empty (WP11b). */
  @targetName("listHasAny") inline def hasAny: Pred = Pred.Exists(Pred.IsNull(Expr.Path(PathCapture.path[Ref[R]](p.each)), negated = true))
  /** An ordered list of references is empty (WP11b). */
  @targetName("listHasNone") inline def hasNone: Pred =
    Pred.Not(Pred.Exists(Pred.IsNull(Expr.Path(PathCapture.path[Ref[R]](p.each)), negated = true)))

/** The terms of `includesAnyId` and `includesAllIds` (F-C4-13), outside the inline methods. */
object RefTerms:
  def refs[R <: Root](ids: Iterable[java.util.UUID]): Vector[Any] = ids.iterator.distinct.map(id => Ref[R](id)).toVector
  def all(each: Expr[?], ids: Iterable[java.util.UUID]): Pred =
    val distinct = ids.iterator.distinct.toVector
    if distinct.isEmpty then Pred.Not(Pred.Exists(Pred.In(each, Vector.empty))) // not exists(false): true
    else distinct.map(id => Pred.Exists(Pred.Cmp(each, "=", Expr.Value(Ref[Root](id)))): Pred).reduce(Pred.And(_, _))

/** A member kept as an array column (3.4): a `SetProperty` or `ListProperty` of values, its elements `T` (1.1, WP15). */
sealed trait ValueArray[C, T]
object ValueArray:
  given set[T]: ValueArray[SetProperty[T], T]   = null
  given list[T]: ValueArray[ListProperty[T], T] = null

extension [C, T](inline p: C)(using ValueArray[C, T])
  /** A set or list of values, an array column (3.4), holds `v` (1.1, WP15): `= any(…)`. A set of references is a link
    * table: `includes`.
    */
  infix inline def holds(v: T): Pred = Pred.Holds(Expr.Path(PathCapture.path[C](p)), v)
  /** The number of values in the array column (1.1, WP15): `where(r => r.principals.cardinality > 0)`. */
  inline def cardinality: Expr[Int] = Expr.Cardinality(Expr.Path(PathCapture.path[C](p)))
extension [E <: Entity](inline e: E)
  /** The entity at this path is a `V` or a subclass of it (1.1, WP15; 3.5): its discriminator, in a query's lambda.
    * `where(u => exists(u.emails.each.credentials.each.isA[PasswordCredential]))`. Combine with `||` for several types.
    */
  inline def isA[V <: E](using t: com.anjunar.scalaee.reflection.TypeToken[V]): Pred =
    Pred.TypeIs(Expr.Path(PathCapture.path[E](e)), Vector(com.anjunar.scalaee.reflection.Reflection.of[V]))
  /** A condition on the entity at this path as the variant `V` (1.1, WP15; 3.5): it is a `V`, and `body`, whose paths
    * start at the variant and reach its own members, holds:
    * `exists(u.emails.each.credentials.each.as[TwitchCredential](t => t.twitchUserId === id))`.
    */
  inline def as[V <: E](inline body: V => Pred)(using t: com.anjunar.scalaee.reflection.TypeToken[V]): Pred =
    Pred.AsVariant(Expr.Path(PathCapture.path[E](e)), com.anjunar.scalaee.reflection.Reflection.of[V], PathCapture.rooted1[V, Pred](body))

// ---- functions, aggregates, tuples -------------------------------------------------------------------------------

/** Some element of the owned collections the predicate walks with `each` fulfils it: `exists(o.lines.each.quantity > 5)`. */
def exists(p: Pred): Pred = Pred.Exists(p)

def count: Expr[Long]                         = Expr.Aggregate("count", None, distinct = false)
def countDistinct[V](e: Expr[V]): Expr[Long]  = Expr.Aggregate("count", Some(e), distinct = true)
def min[V](e: Expr[V]): Expr[V]               = Expr.Aggregate("min", Some(e), distinct = false)
def max[V](e: Expr[V]): Expr[V]               = Expr.Aggregate("max", Some(e), distinct = false)
def sum[V](e: Expr[V]): Expr[BigDecimal]      = Expr.Aggregate("sum", Some(e), distinct = false)
def avg[V](e: Expr[V]): Expr[BigDecimal]      = Expr.Aggregate("avg", Some(e), distinct = false)
def lower(e: Expr[String]): Expr[String]      = Expr.Function("lower", Vector(e), "text")
def upper(e: Expr[String]): Expr[String]      = Expr.Function("upper", Vector(e), "text")
/** The text without leading and trailing spaces (1.1, WP15). */
def trim(e: Expr[String]): Expr[String]       = Expr.Function("trim", Vector(e), "text")
/** The text's number of characters (1.1, WP15). */
def length(e: Expr[String]): Expr[Int]        = Expr.Function("length", Vector(e), "int4")
/** `e`'s value, `fallback` where it is NULL (1.1, WP15): `coalesce(o.note.col, "")`. */
def coalesce[V](e: Expr[Option[V]], fallback: V): Expr[V]       = Expr.Coalesce(Vector(e, Expr.Value(fallback)))
/** `e`'s value, `fallback`'s where it is NULL (1.1, WP15). */
def coalesce[V](e: Expr[Option[V]], fallback: Expr[V]): Expr[V] = Expr.Coalesce(Vector(e, fallback))
/** Texts joined (1.1, WP15): `concat(u.firstName.col, " ", u.lastName.col)`; a `String` is a bound text. NULL where one
  * of them is NULL: wrap an optional member in `coalesce`.
  */
def concat(items: (Expr[?] | String)*): Expr[String] =
  Expr.Concat(items.toVector.map {
    case s: String  => Expr.Value(s)
    case e: Expr[?] => e
  })
/** `e` as the SQL type `sqlType` (1.1, WP15), the mapping's PostgreSQL name (`text`, `int4`, `int8`, `numeric`, `uuid`,
  * `date`, …): `cast[String](o.amount.col, "text")`.
  */
def cast[V](e: Expr[?], sqlType: String): Expr[V] = Expr.Cast(e, sqlType)
/** The start of `case when p then e … else … end` (1.1, WP15): `when(o.total > 100, "big").otherwise("small")`. */
def when[V](p: Pred, e: Expr[V]): Expr.Case[V] = Expr.Case(Vector(p -> e), None)
/** The start of a `case` with a value in its first branch (1.1, WP15). */
def when[V](p: Pred, v: V): Expr.Case[V]       = Expr.Case(Vector(p -> Expr.Value(v)), None)

def tuple[A, B](a: Expr[A], b: Expr[B]): Expr[(A, B)]                               = Expr.Tuple(Vector(a, b))
def tuple[A, B, C](a: Expr[A], b: Expr[B], c: Expr[C]): Expr[(A, B, C)]             = Expr.Tuple(Vector(a, b, c))
def tuple[A, B, C, D](a: Expr[A], b: Expr[B], c: Expr[C], d: Expr[D]): Expr[(A, B, C, D)] = Expr.Tuple(Vector(a, b, c, d))

// ---- window functions (7.3, 1.1, D3) -------------------------------------------------------------------------------

/** The row's number in its partition, from 1. */
def rowNumber: Expr.Window[Long] = Expr.Window("row_number", Vector.empty, Vector.empty, Vector.empty)
/** The row's rank in its partition, with gaps after ties. */
def rank: Expr.Window[Long] = Expr.Window("rank", Vector.empty, Vector.empty, Vector.empty)
/** The row's rank in its partition, without gaps. */
def denseRank: Expr.Window[Long] = Expr.Window("dense_rank", Vector.empty, Vector.empty, Vector.empty)
/** The value of `e` `offset` rows before this one in the partition's order; `None` before the first. */
def lag[V](e: Expr[V], offset: Int = 1): Expr.Window[Option[V]] =
  Expr.Window("lag", Vector(e, Expr.Raw(Fragment(Seq(offset.toString), Nil), "int4")), Vector.empty, Vector.empty)
/** The value of `e` `offset` rows after this one in the partition's order; `None` after the last. */
def lead[V](e: Expr[V], offset: Int = 1): Expr.Window[Option[V]] =
  Expr.Window("lead", Vector(e, Expr.Raw(Fragment(Seq(offset.toString), Nil), "int4")), Vector.empty, Vector.empty)

// ---- PostgreSQL itself: sql"…" (7.3) -------------------------------------------------------------------------------

/** SQL text with bound arguments, never spliced: `sql"r.note ~ ${pattern}"`. Usable as a condition (`raw`), as a typed
  * expression (`rawExpr`) and as a statement of its own (`Session.rows`).
  */
final case class Fragment(parts: Seq[String], args: Seq[Any]):
  /** This fragment followed by `other` (1.1, WP15, F-UP14): a condition added on a branch,
    * `base ++ credential.fold(sql"")(c => sql" and t.credential_id = ${c}::uuid") ++ sql" limit 1"`.
    */
  def ++(other: Fragment): Fragment =
    Fragment((parts.init :+ (parts.last + other.parts.head)) ++ other.parts.tail, args ++ other.args)

object Fragment:
  /** No text, no arguments: the neutral element of `++`. */
  val empty: Fragment = Fragment(Seq(""), Nil)
  /** Fragments joined with `separator` between them (1.1, WP15): `Fragment.join(conditions, " and ")`. */
  def join(fragments: Seq[Fragment], separator: String): Fragment =
    if fragments.isEmpty then empty
    else fragments.tail.foldLeft(fragments.head)((a, b) => a ++ Fragment(Seq(separator), Nil) ++ b)
  /** An argument as a text parameter: PostgreSQL types it from its context. */
  def text(arg: Any): String | Null = arg match
    case null                 => null
    case None                 => null
    case Some(x)              => text(x)
    case r: Ref[?]            => r.id.map(_.toString).orNull
    case e: scala.reflect.Enum => e.toString
    case i: java.time.Instant => i.toString
    case b: Array[Byte]       => Bytes.hex(b)
    case other                => other.toString

/** A fragment of the database's own SQL (7.3), bound to its dialect by nature (Q-O16); its arguments are parameters. */
extension (sc: StringContext) def sql(args: Any*): Fragment = Fragment(sc.parts, args)

/** A `sql"…"` condition inside a query's lambda. */
def raw(f: Fragment): Pred = Pred.Raw(f)

/** A `sql"…"` expression of the SQL type `sqlType` (`text`, `int8`, `numeric`, …). */
def rawExpr[V](f: Fragment, sqlType: String): Expr[V] = Expr.Raw(f, sqlType)

/** A `sql"…"` statement with its sources declared (7.3, 8.1; 1.1, D4): `s.rows(sql"select n.title from note n".from[Note])`.
  * In a session of a tenant every declared tenant-scoped source is read through the tenant's rows only, as every other
  * query is. Without a declaration such a session refuses a fragment that names a tenant-scoped table.
  */
final case class DeclaredSql(fragment: Fragment, sources: Vector[com.anjunar.scalaee.reflection.TypeToken[?]]):
  /** One more source. */
  def from[T <: Root](using t: com.anjunar.scalaee.reflection.TypeToken[T]): DeclaredSql = copy(sources = sources :+ t)

extension (f: Fragment)
  /** Declares the root type whose table the fragment reads (D4). */
  def from[T <: Root](using t: com.anjunar.scalaee.reflection.TypeToken[T]): DeclaredSql = DeclaredSql(f, Vector(t))
