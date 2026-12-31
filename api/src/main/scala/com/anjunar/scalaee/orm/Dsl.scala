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
  /** A part of a date, a date and time or an instant (1.1, WP22, G1): `year`, `month`, `day`, `hour`, `minute`, or
    * `epoch`, the whole seconds since 1970-01-01T00:00Z. An instant is read in UTC. Built by `year(…)` and the others.
    */
  final case class DatePart[V](field: String, e: Expr[?]) extends Expr[V]
  /** The greatest (or least) of `items`, NULLs left out; NULL where all are (1.1, WP22, G1): built by `greatest` and
    * `least`. Typed by the first item with a column.
    */
  final case class Extreme[V](greatest: Boolean, items: Vector[Expr[?]]) extends Expr[V]
  /** The languages a localized member (8.2) holds a value in, sorted (1.1, WP22, G6): built by `p.locales`. */
  final case class Locales(path: Path[?]) extends Expr[Vector[String]]
  /** A localized member's values by language, without the fallback chain (1.1, WP22, G6): built by `p.translations`. */
  final case class Translations[V](path: Path[?]) extends Expr[V]
  /** The value of the language `inSomeLocale` ranges over (1.1, WP22, G6); only inside its condition. */
  final case class LocaleValue[V]() extends Expr[V]
  /** The root at a path as a reference to it, its id (1.1, WP22, G4): built by `c.ref`, to compare a reference column
    * with a query's own root, `r.comment.col === c.ref`.
    */
  final case class EntityRef[V](path: Path[?]) extends Expr[V]
  /** The space of the root at a path (2.1, 8.1.1): built by `p.space`. */
  final case class SpaceOf(path: Path[?]) extends Expr[java.util.UUID]
  /** How alike two texts are, from 0 to 1, by trigrams (1.1, WP22, G9): PostgreSQL's `pg_trgm`, which the database
    * must have; SQLite refuses it. Built by `similarity`.
    */
  final case class Similarity(a: Expr[?], b: Expr[?]) extends Expr[Double]

/** A condition. Combined with `&&`, `||` and `!`. */
sealed trait Pred:
  def &&(other: Pred): Pred = Pred.And(this, other)
  def ||(other: Pred): Pred = Pred.Or(this, other)
  def unary_! : Pred        = Pred.Not(this)

object Pred:
  /** A condition written outside a query as its `where` lambda would be (1.1, WP23): a search provider's
    * `Pred.of[Ticket](_.status === status)`, added later with `withPred` or `deleteMatching`. The lambda is one clause
    * with a scope of its own; its paths start at the root of the query the condition is added to.
    */
  inline def of[T](inline body: T => Pred): Pred = PathCapture.rooted1[T, Pred](body)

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
  /** Some row of the root `root` fulfils `condition` (1.1, WP22, G4): a correlated subquery, built by `existsIn`. The
    * paths of `scope`, its lambda's, start at that root; every other path belongs to the query around it, so that
    * `existsIn[Report](x => x.comment.col === c.ref)` names the outer `c`.
    */
  final case class ExistsIn(root: com.anjunar.scalaee.reflection.ClassDescriptor[?], scope: PathScope, condition: Pred) extends Pred
  /** `e` starts with, ends with or contains `text`, taken literally: `%`, `_` and `\` in it match themselves (1.1,
    * WP22, G11). `kind` is `prefix`, `suffix` or `infix`. Built by `startsWith`, `endsWith` and `includesText`.
    */
  final case class TextMatch(e: Expr[?], kind: String, text: String, caseInsensitive: Boolean) extends Pred
  /** In some language of the localized member at `path`, `condition` holds of its value there, `Expr.LocaleValue`
    * (1.1, WP22, G6): built by `p.inSomeLocale(v => …)`.
    */
  final case class InSomeLocale(path: Expr.Path[?], condition: Pred) extends Pred

/** An order key. */
final case class Sort(e: Expr[?], ascending: Boolean)

object Sort:
  /** An order key written outside a query as its `orderBy` lambda would be (1.1, WP23): `Sort.of[Post](_.created.desc)`,
    * added later with `withSort`.
    */
  inline def of[T](inline body: T => Sort): Sort = PathCapture.rooted1[T, Sort](body)

  /** Several order keys of one lambda (1.1, WP23), a search's default order: `Sort.all[Post](p => Seq(p.created.desc,
    * p.id.asc))`.
    */
  inline def all[T](inline body: T => Seq[Sort]): Seq[Sort] = PathCapture.rooted1[T, Seq[Sort]](body)

  /** As the companion the compiler wrote for 1.0, which TASTy-MiMa holds 1.1 to. */
  override def toString: String = "Sort"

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

/** Paths at a query's root that no lambda of the query names (1.1, WP15, D-S5; WP23): from a selector, `Paths.of[User](_.nickName)`,
  * whose members the compiler checks, or from a name that arrives at run time, `Paths.named[User, String]("nickName")`,
  * which only the query's compilation checks. The members are members of the root, then of embedded classes or owned
  * to-one entities on the way. Such a path may sit beside the lambda's paths of one clause.
  */
object Paths:
  /** The scope of every named path: no lambda's, so the compiler takes it at the query's root. */
  val scope: PathScope = new PathScope

  /** The path a selector names, at the query's root (1.1, WP23): `Paths.of[Post](_.publishedAt)` is an
    * `Expr[Instant]`. The capture protocol names the members as a query's lambda does, so a misspelt member does not
    * compile. Selectors whose members a request names at run time, a search's sortable members, are
    * `PropertyPath.all` given to `at`.
    */
  inline def of[T]: Of[T] = new Of[T]

  /** `Paths.of[T]` waiting for its selector, so that the member's type is inferred. */
  final class Of[T]:
    inline def apply[V](inline select: T => Property[V]): Expr[V] =
      at(PathCapture.rooted1[T, Captured[V]](t => PathCapture.path[V](select(t))).path)

  /** A path at the query's root (1.1, WP23): a selector's, `Paths.at(PropertyPath[Post](_.slug))`. */
  def at[V](path: PropertyPath[?, V]): Expr[V] = Expr.Path(Captured(scope, 0, path))
  def named[T, V](members: String*)(using t: com.anjunar.scalaee.reflection.TypeToken[T]): Expr[V] =
    if members.isEmpty then throw new IllegalArgumentException("a named path needs at least one member")
    Expr.Path(Captured(scope, 0, PropertyPath.fromSteps[T](t, members.map(PathStep.Member(_))*).asInstanceOf[PropertyPath[?, V]]))

/** `like` and `ilike` on a text expression (1.1, WP15): a named path, `lower(…)`, `concat(…)`. */
extension (e: Expr[String])
  infix def like(pattern: String): Pred  = Pred.Like(e, pattern, caseInsensitive = false)
  infix def ilike(pattern: String): Pred = Pred.Like(e, pattern, caseInsensitive = true)
  /** The text starts with `prefix`, taken literally (1.1, WP22, G11): no character of it is a wildcard. */
  infix def startsWith(prefix: String): Pred   = Pred.TextMatch(e, "prefix", prefix, caseInsensitive = false)
  /** `startsWith` ignoring case. */
  infix def istartsWith(prefix: String): Pred  = Pred.TextMatch(e, "prefix", prefix, caseInsensitive = true)
  /** The text ends with `suffix`, taken literally (1.1, WP22, G11). */
  infix def endsWith(suffix: String): Pred     = Pred.TextMatch(e, "suffix", suffix, caseInsensitive = false)
  /** The text contains `part`, taken literally (1.1, WP22, G11). */
  infix def includesText(part: String): Pred   = Pred.TextMatch(e, "infix", part, caseInsensitive = false)
  /** `includesText` ignoring case. */
  infix def iincludesText(part: String): Pred  = Pred.TextMatch(e, "infix", part, caseInsensitive = true)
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
  /** The languages a localized member holds a value in, sorted (1.1, WP22, G6): `select(p => tuple(p.id.col, p.title.locales))`. */
  inline def locales: Expr[Vector[String]] = Expr.Locales(Expr.Path(PathCapture.path[T](p)))
  /** A localized member's values by language, without the fallback chain (1.1, WP22, G6); no languages: an empty map. */
  inline def translations: Expr[Map[String, T]] = Expr.Translations(Expr.Path(PathCapture.path[T](p)))
  /** In some language of a localized member, `condition` holds of its value there (1.1, WP22, G6), whichever languages
    * the database is configured for: `where(p => p.content.inSomeLocale(_.includesText(address)))`.
    */
  inline def inSomeLocale(condition: Expr[T] => Pred): Pred =
    Pred.InSomeLocale(Expr.Path(PathCapture.path[T](p)), condition(Expr.LocaleValue[T]()))

extension (inline p: Property[String])
  infix inline def like(pattern: String): Pred  = Pred.Like(Expr.Path(PathCapture.path[String](p)), pattern, caseInsensitive = false)
  infix inline def ilike(pattern: String): Pred = Pred.Like(Expr.Path(PathCapture.path[String](p)), pattern, caseInsensitive = true)
  /** The text starts with `prefix`, taken literally (1.1, WP22, G11): `v.path.startsWith(prefix + "/")`. */
  infix inline def startsWith(prefix: String): Pred =
    Pred.TextMatch(Expr.Path(PathCapture.path[String](p)), "prefix", prefix, caseInsensitive = false)
  /** `startsWith` ignoring case. */
  infix inline def istartsWith(prefix: String): Pred =
    Pred.TextMatch(Expr.Path(PathCapture.path[String](p)), "prefix", prefix, caseInsensitive = true)
  /** The text ends with `suffix`, taken literally (1.1, WP22, G11). */
  infix inline def endsWith(suffix: String): Pred =
    Pred.TextMatch(Expr.Path(PathCapture.path[String](p)), "suffix", suffix, caseInsensitive = false)
  /** The text contains `part`, taken literally (1.1, WP22, G11). */
  infix inline def includesText(part: String): Pred =
    Pred.TextMatch(Expr.Path(PathCapture.path[String](p)), "infix", part, caseInsensitive = false)
  /** `includesText` ignoring case. */
  infix inline def iincludesText(part: String): Pred =
    Pred.TextMatch(Expr.Path(PathCapture.path[String](p)), "infix", part, caseInsensitive = true)

extension (inline p: Property[Option[String]])
  @targetName("optionLike") infix inline def like(pattern: String): Pred =
    Pred.Like(Expr.Path(PathCapture.path[Option[String]](p)).asInstanceOf[Expr[String]], pattern, caseInsensitive = false)
  @targetName("optionIlike") infix inline def ilike(pattern: String): Pred =
    Pred.Like(Expr.Path(PathCapture.path[Option[String]](p)).asInstanceOf[Expr[String]], pattern, caseInsensitive = true)
  /** An optional text starts with `prefix`, taken literally (1.1, WP22, G11); false where it is empty. */
  @targetName("optionStartsWith") infix inline def startsWith(prefix: String): Pred =
    Pred.TextMatch(Expr.Path(PathCapture.path[Option[String]](p)), "prefix", prefix, caseInsensitive = false)
  @targetName("optionIstartsWith") infix inline def istartsWith(prefix: String): Pred =
    Pred.TextMatch(Expr.Path(PathCapture.path[Option[String]](p)), "prefix", prefix, caseInsensitive = true)
  @targetName("optionEndsWith") infix inline def endsWith(suffix: String): Pred =
    Pred.TextMatch(Expr.Path(PathCapture.path[Option[String]](p)), "suffix", suffix, caseInsensitive = false)
  @targetName("optionIncludesText") infix inline def includesText(part: String): Pred =
    Pred.TextMatch(Expr.Path(PathCapture.path[Option[String]](p)), "infix", part, caseInsensitive = false)
  @targetName("optionIincludesText") infix inline def iincludesText(part: String): Pred =
    Pred.TextMatch(Expr.Path(PathCapture.path[Option[String]](p)), "infix", part, caseInsensitive = true)

extension [T](inline p: Property[Option[T]])
  inline def isEmpty: Pred   = Pred.IsNull(Expr.Path(PathCapture.path[Option[T]](p)), negated = false)
  inline def isDefined: Pred = Pred.IsNull(Expr.Path(PathCapture.path[Option[T]](p)), negated = true)

extension [R <: Root](inline e: R)
  /** The root at this path as a reference to it (1.1, WP22, G4): its id, compared with a reference column,
    * `existsIn[Report](x => x.comment.col === c.ref)`, or selected as a `Ref`.
    */
  inline def ref: Expr[Ref[R]] = Expr.EntityRef(Expr.Path(PathCapture.path[R](e)))
  /** The space the root at this path belongs to (2.1, 8.1.1), of a `@SpaceScoped` root: a column no member stands for. In
    * a session that reads every space it tells the rows apart, `select(p => tuple(p.space, count))`,
    * `join[Area]((p, a) => p.space === a.id.col)`; in a session of one space it is always that one.
    */
  inline def space: Expr[java.util.UUID] = Expr.SpaceOf(Expr.Path(PathCapture.path[R](e)))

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

/** Some root `B` fulfils `body` (1.1, WP22, G4): a correlated subquery, `exists (select 1 from B … where …)`. Paths at
  * the lambda's parameter start at `B`; paths at the lambda of the query around it name that query's row:
  * `s.query[Comment].where(c => c.status === Pending || existsIn[Report](x => x.comment.col === c.ref && !x.resolved))`.
  * Negate it with `!`. A self-correlation is fine: `existsIn[Visit](n => n.session.col === v.session.col)`.
  */
inline def existsIn[B <: Root](inline body: B => Pred)(using t: com.anjunar.scalaee.reflection.TypeToken[B]): Pred =
  PathCapture.rooted1[B, Pred](b => Correlation.of(com.anjunar.scalaee.reflection.Reflection.of[B], PathCapture.path[java.util.UUID](b.id), body(b)))

/** What `existsIn` builds, outside the inline method (1.1, WP22): the witness is a path at the subquery's own
  * parameter, captured in the same evaluation as the condition, so its scope tells the subquery's paths from the outer
  * query's, a self-correlation included.
  */
object Correlation:
  def of(root: com.anjunar.scalaee.reflection.ClassDescriptor[?], witness: Captured[?], condition: Pred): Pred =
    Pred.ExistsIn(root, witness.scope, condition)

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
/** An expression that may be NULL although its type is not optional, an aggregate over no rows above all, with
  * `fallback` there (1.1, WP22, G5): `coalesce(sum(v.size.col), BigDecimal(0))`.
  */
@targetName("coalesceValue") def coalesce[V](e: Expr[V], fallback: V): Expr[V] = Expr.Coalesce(Vector(e, Expr.Value(fallback)))
/** `coalesce` of a non-optional expression with another expression (1.1, WP22, G5). */
@targetName("coalesceExpr") def coalesce[V](e: Expr[V], fallback: Expr[V]): Expr[V] = Expr.Coalesce(Vector(e, fallback))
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
// wider rows (1.1, WP22, G2): a projection decodes any width
def tuple[A, B, C, D, E](a: Expr[A], b: Expr[B], c: Expr[C], d: Expr[D], e: Expr[E]): Expr[(A, B, C, D, E)] =
  Expr.Tuple(Vector(a, b, c, d, e))
def tuple[A, B, C, D, E, F](a: Expr[A], b: Expr[B], c: Expr[C], d: Expr[D], e: Expr[E], f: Expr[F]): Expr[(A, B, C, D, E, F)] =
  Expr.Tuple(Vector(a, b, c, d, e, f))
def tuple[A, B, C, D, E, F, G](a: Expr[A], b: Expr[B], c: Expr[C], d: Expr[D], e: Expr[E], f: Expr[F], g: Expr[G])
    : Expr[(A, B, C, D, E, F, G)] = Expr.Tuple(Vector(a, b, c, d, e, f, g))
def tuple[A, B, C, D, E, F, G, H](a: Expr[A], b: Expr[B], c: Expr[C], d: Expr[D], e: Expr[E], f: Expr[F], g: Expr[G],
    h: Expr[H]): Expr[(A, B, C, D, E, F, G, H)] = Expr.Tuple(Vector(a, b, c, d, e, f, g, h))
def tuple[A, B, C, D, E, F, G, H, I](a: Expr[A], b: Expr[B], c: Expr[C], d: Expr[D], e: Expr[E], f: Expr[F], g: Expr[G],
    h: Expr[H], i: Expr[I]): Expr[(A, B, C, D, E, F, G, H, I)] = Expr.Tuple(Vector(a, b, c, d, e, f, g, h, i))
def tuple[A, B, C, D, E, F, G, H, I, J](a: Expr[A], b: Expr[B], c: Expr[C], d: Expr[D], e: Expr[E], f: Expr[F],
    g: Expr[G], h: Expr[H], i: Expr[I], j: Expr[J]): Expr[(A, B, C, D, E, F, G, H, I, J)] =
  Expr.Tuple(Vector(a, b, c, d, e, f, g, h, i, j))
def tuple[A, B, C, D, E, F, G, H, I, J, K](a: Expr[A], b: Expr[B], c: Expr[C], d: Expr[D], e: Expr[E], f: Expr[F],
    g: Expr[G], h: Expr[H], i: Expr[I], j: Expr[J], k: Expr[K]): Expr[(A, B, C, D, E, F, G, H, I, J, K)] =
  Expr.Tuple(Vector(a, b, c, d, e, f, g, h, i, j, k))
def tuple[A, B, C, D, E, F, G, H, I, J, K, L](a: Expr[A], b: Expr[B], c: Expr[C], d: Expr[D], e: Expr[E], f: Expr[F],
    g: Expr[G], h: Expr[H], i: Expr[I], j: Expr[J], k: Expr[K], l: Expr[L]): Expr[(A, B, C, D, E, F, G, H, I, J, K, L)] =
  Expr.Tuple(Vector(a, b, c, d, e, f, g, h, i, j, k, l))

// ---- dates and times (1.1, WP22, G1) -------------------------------------------------------------------------------

/** A type whose values are points in time a query can take apart: `LocalDate`, `LocalDateTime`, `Instant`, or an
  * `Option` of one (1.1, WP22, G1).
  */
sealed trait Dated[V]
object Dated:
  given date: Dated[java.time.LocalDate]                     = null
  given dateTime: Dated[java.time.LocalDateTime]             = null
  given instant: Dated[java.time.Instant]                    = null
  given optionalDate: Dated[Option[java.time.LocalDate]]         = null
  given optionalDateTime: Dated[Option[java.time.LocalDateTime]] = null
  given optionalInstant: Dated[Option[java.time.Instant]]        = null

/** The year (1.1, WP22, G1); an instant's in UTC. NULL where `e` is. */
def year[V](e: Expr[V])(using Dated[V]): Expr[Int]   = Expr.DatePart("year", e)
/** The month, 1 to 12 (1.1, WP22, G1). */
def month[V](e: Expr[V])(using Dated[V]): Expr[Int]  = Expr.DatePart("month", e)
/** The day of the month, 1 to 31 (1.1, WP22, G1). */
def day[V](e: Expr[V])(using Dated[V]): Expr[Int]    = Expr.DatePart("day", e)
/** The hour, 0 to 23 (1.1, WP22, G1); a date's is 0. */
def hour[V](e: Expr[V])(using Dated[V]): Expr[Int]   = Expr.DatePart("hour", e)
/** The minute, 0 to 59 (1.1, WP22, G1). */
def minute[V](e: Expr[V])(using Dated[V]): Expr[Int] = Expr.DatePart("minute", e)
/** The whole seconds since 1970-01-01T00:00Z, the fraction cut off (1.1, WP22, G1); a date and time without a zone
  * and a date as if in UTC.
  */
def epochSeconds[V](e: Expr[V])(using Dated[V]): Expr[Long] = Expr.DatePart("epoch", e)
/** The whole seconds from `from` to `to`, each cut to its second (1.1, WP22, G1): `epochSeconds(to) - epochSeconds(from)`. */
def secondsBetween[A, B](from: Expr[A], to: Expr[B])(using Dated[A], Dated[B]): Expr[Long] =
  Expr.Op("-", Expr.DatePart[Long]("epoch", to), Expr.DatePart[Long]("epoch", from))
/** The greatest of the values, NULLs left out (1.1, WP22, G1): `greatest(s.lastSeenAt.col, s.endedAt.col)`. */
def greatest[V](first: Expr[V], more: (Expr[V] | Expr[Option[V]])*): Expr[V] = Expr.Extreme(greatest = true, first +: more.toVector)
/** The least of the values, NULLs left out (1.1, WP22, G1). */
def least[V](first: Expr[V], more: (Expr[V] | Expr[Option[V]])*): Expr[V]    = Expr.Extreme(greatest = false, first +: more.toVector)

// ---- text similarity (1.1, WP22, G9) -------------------------------------------------------------------------------

/** How alike two texts are, 0 to 1, by trigrams (1.1, WP22, G9): PostgreSQL's `pg_trgm`, which the database must have;
  * SQLite refuses it. `where(u => similarity(lower(u.nickName.col), name) >= 0.3)`.
  */
def similarity(a: Expr[String], b: String): Expr[Double] = Expr.Similarity(a, Expr.Value(b))
/** `similarity` of two expressions (1.1, WP22, G9). */
def similarity(a: Expr[String], b: Expr[String]): Expr[Double] = Expr.Similarity(a, b)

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
