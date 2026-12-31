package com.anjunar.scalaee.orm.core

import scala.collection.mutable

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.Mapping.quote
import com.anjunar.scalaee.property.path.{Captured, PathScope, PathStep}

/** A compiled statement: its text and its parameters as text (NULL as `null`), in `$n` order.
  *
  * 1.1 keeps 1.0's shape, so that 1.1 links where 1.0 did (`apiCheck`, 14.7 D1): a third field would change the
  * constructor, `apply` and `copy`, and TASTy-MiMa reported the generated `toString` missing in each variant with an
  * explicit companion. So the counting statements are a subclass, [[CountingCompiled]], and the class is no longer final.
  */
case class Compiled(sql: String, params: Vector[String | Null])

/** A statement whose count is the number of rows it answers, not its one row's value (a dialect whose DML cannot sit in a
  * CTE, 14.4; SQLite's `update … returning 1`).
  */
private[orm] final class CountingCompiled(sql: String, params: Vector[String | Null]) extends Compiled(sql, params)

private[orm] object SqlQueryCompiler:
  /** What a fragment that reads another table has: `select … from`, `table …`, a `join`. */
  val Subquery: scala.util.matching.Regex = """(?i)\b(?:from|join|table)\b""".r

  /** A locale a query names, as it stands in the statement: letters, digits, `-` and `_`, as in `de`, `de-CH` and
    * `de_CH`, else an `IllegalArgumentException`. It may come from a request, and a literal is safe only as far as the
    * database reads it as this compiler does (PostgreSQL's `standard_conforming_strings`).
    */
  def localeLiteral(locale: String): String =
    def plain(c: Char): Boolean = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '_'
    if locale.isEmpty || !locale.forall(plain) then throw new IllegalArgumentException("not a locale's name: letters, digits, '-' and '_'")
    locale

  /** The codec of a bound value where no column types it (1.1, WP15: a `case` branch, `coalesce`'s fallback, `concat`). */
  def codecOfValue(v: Any): Option[Codec] = v match
    case _: String                  => Some(Codec.Text)
    case _: Int                     => Some(Codec.Int4)
    case _: Long                    => Some(Codec.Int8)
    case _: Double                  => Some(Codec.Float8)
    case _: Boolean                 => Some(Codec.Bool)
    case _: BigDecimal              => Some(Codec.Numeric)
    case _: java.math.BigDecimal    => Some(Codec.JavaBigDecimal)
    case _: java.util.UUID          => Some(Codec.Uuid)
    case _: java.time.Instant       => Some(Codec.Timestamp)
    case _: java.time.LocalDate     => Some(Codec.LocalDate)
    case _: java.time.LocalDateTime => Some(Codec.LocalDateTime)
    case _: java.time.LocalTime     => Some(Codec.LocalTime)
    case _                          => None

/** PostgreSQL's rendering of captured queries (the leaves of [[SqlQueryCompiler]] as they are). */
private[orm] final class PostgresQueryCompiler(root: EntityMapping, locales: Seq[String] = Nil) extends SqlQueryCompiler(root, locales)

/** The rendering of captured queries for one root type (docs/ARCHITECTURE.md 7.1 to 7.3; the dialect seam, 14.4).
  *
  * A path is walked over the mapping, never over objects: a column ends it; a reference followed by its `get` (the
  * step after a `Ref` column, so the ORM's own type, 7.2) is a left join on the target's key; an owned to-one entity a
  * left join on its owner's key; an owned list or set (`each`) is allowed only inside `exists`, where it becomes the
  * subquery's source. A join is reused for the same route in the same scope. Parameters are bound as text and cast to
  * the column's type.
  *
  * Every source, join and `exists` source of a tenant-scoped aggregate carries the tenant condition (8.1), one of a
  * space-scoped aggregate the space's too (8.1.1); a variant of
  * a hierarchy its discriminator (3.5); a localized column is read in the session's locale (8.2).
  */
private[orm] class SqlQueryCompiler(val root: EntityMapping, protected val locales: Seq[String] = Nil) extends QueryCompiler:
  require(root.isRoot)

  // ---- the dialect's leaves: PostgreSQL's here, another dialect overrides them (14.4) -------------------------------

  /** The `n`th parameter as a value of `sqlType` (the mapping's PostgreSQL name). */
  protected def cast(n: Int, sqlType: String): String = "$" + n + "::" + sqlType
  /** A parameter's text as the dialect binds a value of `sqlType`. */
  protected def paramText(v: String | Null, sqlType: String): String | Null = v
  /** A `sql"…"` fragment's `n`th parameter. */
  protected def placeholder(n: Int): String = "$" + n
  protected def jsonArray(items: Seq[String]): String = items.mkString("json_build_array(", ", ", ")")
  override def pairRow(a: String, b: String): String = jsonArray(Seq(a, b))
  /** An expression answered as text. */
  protected def asText(e: String): String = e + "::text"
  /** A localized column read in the session's locale (8.2). */
  protected def localized(column: String, c: ColumnMapping): String =
    Statements.localizedRead(column, Statements.languages(c, locales), !c.codec.nullable)
  /** A localized column in exactly the locale `locale` (an SQL text expression), no fallback (WP2). */
  protected def inLocale(column: String, locale: String): String = column + " ->> " + locale
  /** A column of a row, as queries compare, order and select it. */
  protected def columnSql(qualified: String, c: ColumnMapping): String = qualified
  protected def like(s: String, pattern: String, ci: Boolean): String = s + (if ci then " ilike " else " like ") + pattern
  /** `s` among `values`, one parameter of JSON. */
  protected def among(s: String, codec: Codec, values: Vector[Json], param: (String | Null, String) => String): String =
    val arr = Json.Arr(values).render
    s + " in (select x::" + codec.sqlType + " from jsonb_array_elements_text(" + param(arr, "jsonb") + ") x)"
  /** A localized column `q` of the root at `t` set to `value` in the session's locale (8.2). */
  protected def localizedSet(q: String, value: String): String =
    q + " = case when " + value + " is null then coalesce(t." + q + ", '{}'::jsonb) - " + Statements.Locale +
      " else coalesce(t." + q + ", '{}'::jsonb) || jsonb_build_object(" + Statements.Locale + ", " + value + ") end"
  /** `e` as a value of `sqlType`, the mapping's PostgreSQL name (1.1, WP15). */
  protected def castExpr(e: String, sqlType: String): String = s"($e)::$sqlType"
  /** Whether the array column `array` holds the parameter `value` (1.1, WP15). */
  protected def arrayHolds(array: String, value: String): String = s"$value = any($array)"
  /** The number of elements of the array column `array`, 0 for NULL (1.1, WP15). */
  protected def arrayLength(array: String): String = s"coalesce(cardinality($array), 0)"
  /** A part of a date or time (1.1, WP22, G1): `field` is `year`, `month`, `day`, `hour`, `minute` or `epoch`;
    * `sqlType` is `e`'s, `date`, `timestamp` or `timestamptz` (read in UTC).
    */
  protected def datePart(field: String, e: String, sqlType: String): String =
    if field == "epoch" then s"floor(extract(epoch from $e))::int8"
    else
      val at = if sqlType == "timestamptz" then s"($e at time zone 'UTC')" else e
      s"extract($field from $at)::int4"
  /** The greatest or least of `items`, NULLs left out (1.1, WP22, G1). */
  protected def extreme(greatest: Boolean, items: Seq[String]): String =
    items.mkString(if greatest then "greatest(" else "least(", ", ", ")")
  /** The sorted keys of the localized column `q` as an array the row's JSON holds (1.1, WP22, G6). */
  protected def localeKeys(q: String): String = s"array(select jsonb_object_keys($q) order by 1)"
  /** The localized column `q`'s object as the row's JSON holds it (1.1, WP22, G6). */
  protected def localeMap(q: String): String = q
  /** A source of the localized column `q`'s entries at `alias`, with the column `value` as text (1.1, WP22, G6). */
  protected def localeEntries(q: String, alias: String): String = s"jsonb_each_text($q) $alias"
  /** How alike two texts are, by trigrams (1.1, WP22, G9). */
  protected def similarity(a: String, b: String): String = s"similarity($a, $b)"
  /** A bulk write (`dml` answers `returning 1` per row) whose answer is the count. */
  protected def counted(dml: String, params: Vector[String | Null]): Compiled =
    Compiled("with w as (" + dml + " returning 1) select count(*)::text from w", params)

  /** The compiler of another root of the same dialect, for a subquery (1.1, WP15). */
  protected def sibling(m: EntityMapping): SqlQueryCompiler = new PostgresQueryCompiler(m, locales)

  /** `select r.id from … where …` over this root, its parameters numbered after those in `params`, which it extends:
    * a subquery of another compiler's statement (1.1, WP15, D-S5).
    */
  private[orm] def idsSelect(preds: Seq[Pred], params: mutable.ArrayBuffer[String | Null]): String =
    val ctx  = new Ctx(Vector.empty, params)
    val main = new Scope(None)
    val (from, where) = fromWhere(preds, ctx, main)
    s"select r.${root.id.quoted} from $from$where"

  /** The conditions every row of `m` at `alias` meets: its tenant's (8.1), its space's (8.1.1), its variant's (3.5). */
  private def conds(m: EntityMapping, alias: String): Seq[String] =
    Statements.inScope(m, alias) ++
      (if m.isVariant then Seq(s"$alias.${quote(m.discriminatorColumn.get)} = '${m.discriminatorValue.get.replace("'", "''")}'") else Nil)

  private def on(m: EntityMapping, alias: String): String = conds(m, alias).map(" and " + _).mkString

  /** One `FROM` scope: the main query or an `exists` subquery. */
  private final class Scope(val parent: Option[Scope]):
    val from    = mutable.ArrayBuffer.empty[String]           // the subquery's sources (exists only)
    val joins   = mutable.LinkedHashMap.empty[String, (String, String)] // route -> (alias, join clause)
    val links   = mutable.ArrayBuffer.empty[String]           // the subquery's correlation conditions
    def owns(route: String): Option[String] = joins.get(route).map(_._1).orElse(parent.flatMap(_.owns(route)))

  /** A statement being compiled; `extra` are the sources after the root (an explicit join, 7.1), at aliases s1, s2, …. */
  private final class Ctx(val extra: Vector[EntityMapping], val params: mutable.ArrayBuffer[String | Null] = mutable.ArrayBuffer.empty,
                          rootAlias: String = "r", extraAlias: String | Null = null):
    def source(slot: Int): (EntityMapping, String) =
      if slot == 0 then (root, rootAlias) else (extra(slot - 1), if extraAlias == null then s"s$slot" else extraAlias.nn)
    /** The sources the statement's paths started at (1.1, WP15: what a bulk update's expression may read). */
    val slots = mutable.Set.empty[Int]
    var aliases = 0
    var scope: PathScope | Null = null
    /** The lambdas of `as[V]` (1.1, WP15): their paths start at the variant's mapping and the entity's alias. */
    var bases: List[(PathScope, EntityMapping, String)] = Nil
    def alias(): String = { aliases += 1; s"j$aliases" }
    /** A projection's expressions (1.1, WP22, G7): `each` outside `exists` joins the elements, one row each. */
    var joinEach = false
    /** The value columns of the `inSomeLocale` conditions being compiled, innermost first (1.1, WP22, G6). */
    var localeValues: List[(String, Codec)] = Nil
    def param(v: String | Null, sqlType: String): String =
      params += paramText(v, sqlType)
      cast(params.size, sqlType)

  /** What a path ends at: the column and the alias of its table. */
  private final case class Column(alias: String, column: ColumnMapping, resultCodec: Option[Codec] = None):
    def codec: Codec = resultCodec.getOrElse(column.codec)
    def sql: String =
      if column.localized then localized(s"$alias.${column.quoted}", column) else columnSql(s"$alias.${column.quoted}", column)

  private def checkScope(c: Captured[?], ctx: Ctx): Unit =
    if ctx.bases.exists(_._1 eq c.scope) then return
    if c.scope eq com.anjunar.scalaee.orm.Paths.scope then return // a named path: at the root, beside a lambda's (1.1, WP15)
    if c.slot > ctx.extra.size then throw new MappingException(s"${c.path.render}: a path at parameter ${c.slot}; this query has ${ctx.extra.size + 1} sources (7.1)")
    if ctx.scope == null then ctx.scope = c.scope
    else if !(ctx.scope eq c.scope) then
      throw new MappingException(s"${c.path.render}: a path of another lambda's scope; each clause binds its own (7.1)")

  private def column(c: Captured[?], ctx: Ctx, scope: Scope): Column =
    walk(c, ctx, scope, entity = false)._3.nn

  /** The entity a path ends at (1.1, WP15: `isA`, `as`): its mapping and its alias. */
  private def entityAt(c: Captured[?], ctx: Ctx, scope: Scope): (EntityMapping, String) =
    val (m, a, _) = walk(c, ctx, scope, entity = true)
    (m, a)

  /** Walks a path over the mapping: to its column, or with `entity` to the entity it ends at (`Column` null then). */
  private def walk(c: Captured[?], ctx: Ctx, scope: Scope, entity: Boolean): (EntityMapping, String, Column | Null) =
    checkScope(c, ctx)
    val steps = c.path.steps
    val based            = ctx.bases.find(_._1 eq c.scope)
    var (m, alias)       = based.fold(ctx.source(c.slot))(b => (b._2, b._3))
    var route            = based.fold(s"${c.slot}")(b => s"@${b._3}")
    if based.isEmpty then ctx.slots += c.slot
    var via              = Vector.empty[String]
    var i                = 0
    var result: Column | Null = null
    def where = c.path.render
    while i < steps.size do
      steps(i) match
        case PathStep.Member(n) =>
          val name = (via :+ n).mkString(".")
          m.columns.find(_.name == name) match
            case Some(col) =>
              col.codec match
                case _: Codec.Reference if steps.lift(i + 1).contains(PathStep.Member("id")) && i + 2 == steps.size =>
                  result = Column(alias, col, Some(new Codec.Optional(Codec.Uuid)))
                  i += 2
                case ref: Codec.Reference if steps.lift(i + 1).contains(PathStep.Member("get")) =>
                  // the ORM's own step: `get` of a `Ref` column is a dereference (7.2), a left join on the target's key
                  val target = m.mapping.of(ref.target)
                  route = s"$route/$name"
                  val a = join(scope, ctx, route, s"left join ${target.quotedTable} %s on %s.${target.id.quoted} = $alias.${col.quoted}${on(target, "%s")}")
                  m = target; alias = a; via = Vector.empty
                  i += 2
                case _ =>
                  if i != steps.size - 1 then throw new MappingException(s"$where: a step after the column ${col.column}")
                  result = Column(alias, col)
                  i += 1
            case None =>
              m.collections.find(_.name == n).filter(_ => via.isEmpty) match
                case Some(coll) if coll.eager =>
                  route = s"$route/$n"
                  val e = coll.element
                  val a = join(scope, ctx, route, s"left join ${e.quotedTable} %s on %s.${quote(coll.ownerColumn)} = $alias.${m.id.quoted}${on(e, "%s")}")
                  m = e; alias = a
                  i += 1
                case Some(coll) =>
                  if !steps.lift(i + 1).contains(PathStep.Element) then
                    throw new MappingException(s"$where: ${coll.path} is a collection; walk it with each inside exists (7.2)")
                  if scope.parent.isEmpty && !ctx.joinEach then
                    throw new MappingException(s"$where: a path through the collection ${coll.path} needs exists(…) (7.2)")
                  val e = coll.element
                  val a = if scope.parent.isEmpty then
                    // a projection's expression (1.1, WP22, G7): the elements joined, one row each
                    route = s"$route/$n[join]"
                    join(scope, ctx, route, s"join ${e.quotedTable} %s on %s.${quote(coll.ownerColumn)} = $alias.${m.id.quoted}${on(e, "%s")}")
                  else
                    route = s"$route/$n[*]"
                    scope.owns(route).getOrElse {
                      val x = ctx.alias()
                      scope.from += s"${e.quotedTable} $x"
                      scope.links += s"$x.${quote(coll.ownerColumn)} = $alias.${m.id.quoted}${on(e, x)}"
                      scope.joins(route) = (x, "")
                      x
                    }
                  m = e; alias = a
                  i += 2
                case None if via.isEmpty && m.links.exists(_.name == n) =>
                  // a many-to-many member (WP11): its link table is the subquery's source, `get` joins the target
                  val l = m.links.find(_.name == n).get
                  if !steps.lift(i + 1).contains(PathStep.Element) then
                    throw new MappingException(s"$where: ${l.path} is a many-to-many member; walk it with each inside exists, or use includes, hasAny, hasNone (WP11)")
                  if scope.parent.isEmpty && !ctx.joinEach then
                    throw new MappingException(s"$where: a path through the many-to-many member ${l.path} needs exists(…) (WP11)")
                  val k = if scope.parent.isEmpty then
                    // a projection's expression (1.1, WP22, G7): the link rows joined, one row each
                    route = s"$route/$n[join]"
                    join(scope, ctx, route, s"join ${l.quotedTable} %s on %s.${quote(l.ownerColumn)} = $alias.${m.id.quoted}")
                  else
                    route = s"$route/$n[*]"
                    scope.owns(route).getOrElse {
                      val x = ctx.alias()
                      scope.from += s"${l.quotedTable} $x"
                      scope.links += s"$x.${quote(l.ownerColumn)} = $alias.${m.id.quoted}"
                      scope.joins(route) = (x, "")
                      x
                    }
                  if steps.lift(i + 2).contains(PathStep.Member("get")) then
                    val target = l.target
                    route = s"$route/get"
                    val a = join(scope, ctx, route, s"join ${target.quotedTable} %s on %s.${target.id.quoted} = $k.${quote(l.targetColumn)}${on(target, "%s")}")
                    m = target; alias = a; via = Vector.empty
                    i += 3
                  else
                    if i + 2 != steps.size then throw new MappingException(s"$where: after each of ${l.path} comes get, or nothing")
                    result = Column(k, l.targetColumnMapping)
                    i += 2
                case None =>
                  if m.columns.exists(_.name.startsWith(name + ".")) then
                    via = via :+ n // an @Embedded member: its columns follow (3.4)
                    i += 1
                  else throw new MappingException(s"$where: ${m.descriptor.name} has no mapped member $name")
        case PathStep.Element => throw new MappingException(s"$where: each on a member that is not an owned collection")
        case other            => throw new MappingException(s"$where: $other is not supported in queries yet")
    if result == null then
      if entity && via.isEmpty && i == steps.size then return (m, alias, null)
      if via.isEmpty && i == steps.size && !alias.matches("r|s[0-9]+") then
        throw new MappingException(s"$where: ends at an entity; compare its id or a column, or use a reference's own column")
      throw new MappingException(s"$where: does not end at a column")
    if entity then throw new MappingException(s"$where: ends at a column, not at an entity")
    (m, alias, result)

  /** A to-one join, in the scope that holds the alias it starts from: `pattern` has `%s` for the new alias twice. */
  private def join(scope: Scope, ctx: Ctx, route: String, pattern: String): String =
    scope.owns(route).getOrElse {
      val a = ctx.alias()
      scope.joins(route) = (a, pattern.replace("%s", a))
      a
    }

  private def text(j: Json): String | Null = j match
    case Json.Null   => null
    case Json.Str(s) => s
    case other       => other.render

  /** An expression's SQL and, where it is a column, its codec. */
  private def expr(e: Expr[?], ctx: Ctx, scope: Scope, typeOf: Option[Codec]): (String, Option[Codec]) = e match
    case Expr.Path(c) =>
      val col = column(c, ctx, scope)
      (col.sql, Some(col.codec))
    case Expr.InLocale(Expr.Path(c), locale) =>
      val col = column(c, ctx, scope)
      if !col.column.localized then throw new MappingException(s"${c.path.render}: in a locale is for @Localized members (8.2, WP2)")
      val q = s"${col.alias}.${col.column.quoted}"
      // a named locale is a literal, the same text on both databases, so that the index per locale (WP2) serves it
      // under generic plans; the session's own is its token
      val sql = locale.fold(inLocale(q, Statements.Locale))(l => s"($q ->> '${SqlQueryCompiler.localeLiteral(l)}')")
      (sql, Some(col.column.codec))
    case Expr.Value(v) =>
      val codec = typeOf.orElse(SqlQueryCompiler.codecOfValue(v))
        .getOrElse(throw new MappingException(s"a value ($v) compared with no column; its type is unknown"))
      // a plain value where the column is optional (`coalesce(o.note.col, "")`, a case's branch)
      val value = codec match
        case _: Codec.Optional if !v.isInstanceOf[Option[?]] => Some(v)
        case _                                               => v
      (ctx.param(text(codec.encode(value)), codec.sqlType), Some(codec))
    case Expr.Coalesce(items) =>
      val (sqls, first) = typedItems(items, ctx, scope, typeOf)
      (sqls.mkString("coalesce(", ", ", ")"), first.map(Codec.underlying))
    case Expr.Extreme(greatest, items) =>
      val (sqls, first) = typedItems(items, ctx, scope, typeOf)
      (if sqls.size == 1 then sqls.head else extreme(greatest, sqls), first.map(Codec.underlying))
    case Expr.DatePart(field, x) =>
      val (s, c) = expr(x, ctx, scope, None)
      val sqlType = c.map(Codec.underlying) match
        case Some(Codec.Timestamp)     => "timestamptz"
        case Some(Codec.LocalDateTime) => "timestamp"
        case Some(Codec.LocalDate)     => "date"
        case _ => throw new MappingException(s"$field: takes a date, a date and time or an instant (1.1, WP22)")
      (datePart(field, s, sqlType), Some(if field == "epoch" then Codec.Int8 else Codec.Int4))
    case Expr.Locales(Expr.Path(c)) =>
      val col = localizedColumn(c, ctx, scope, "locales")
      (localeKeys(s"${col.alias}.${col.column.quoted}"), Some(new Codec.ArrayOf(Codec.Text, false)))
    case Expr.Translations(Expr.Path(c)) =>
      val col = localizedColumn(c, ctx, scope, "translations")
      (localeMap(s"${col.alias}.${col.column.quoted}"), Some(new Codec.LocalizedMap(col.column.codec)))
    case Expr.LocaleValue() =>
      val (s, c) = ctx.localeValues.headOption.getOrElse(
        throw new MappingException("the value of a language is for the condition of inSomeLocale (1.1, WP22)"))
      (s, Some(c))
    case Expr.EntityRef(Expr.Path(c)) =>
      val (m, a) = entityAt(c, ctx, scope)
      if !m.isRoot then throw new MappingException(s"${c.path.render}: ref is for a root; an owned entity has no reference (3.2)")
      (s"$a.${m.id.quoted}", Some(new Codec.Reference(m.descriptor.id, root.mapping)))
    case Expr.SpaceOf(Expr.Path(c)) =>
      val (m, a) = entityAt(c, ctx, scope)
      if !m.isRoot || !m.spaceScoped then
        throw new MappingException(s"${c.path.render}: space is for a @SpaceScoped root; ${m.descriptor.name} has none (8.1.1)")
      (s"$a.${quote(Statements.SpaceColumn)}", Some(Codec.Uuid))
    case Expr.Similarity(a, b) =>
      (similarity(expr(a, ctx, scope, Some(Codec.Text))._1, expr(b, ctx, scope, Some(Codec.Text))._1), Some(Codec.Float8))
    case Expr.Cast(x, sqlType) =>
      (castExpr(expr(x, ctx, scope, None)._1, sqlType), Some(Codec.ofSqlType(sqlType)))
    case Expr.Concat(items) =>
      (items.map(x => expr(x, ctx, scope, Some(Codec.Text))._1).mkString("(", " || ", ")"), Some(Codec.Text))
    case Expr.Cardinality(a) =>
      val (s, c) = expr(a, ctx, scope, None)
      if !c.map(Codec.underlying).exists(_.isInstanceOf[Codec.ArrayOf]) then
        throw new MappingException("cardinality is for a set or list of values, an array column (3.4)")
      (arrayLength(s), Some(Codec.Int4))
    case Expr.Case(branches, fallback) =>
      val typed = (branches.map(_._2) ++ fallback).collectFirst { case x if !x.isInstanceOf[Expr.Value[?]] => x }
      val codec = typed.map(x => expr(x, ctx, scope, typeOf)._2).getOrElse(typeOf)
      val whens = branches.map((p, x) => s" when ${pred(p, ctx, scope)} then ${expr(x, ctx, scope, codec)._1}")
      val other = fallback.map(x => s" else ${expr(x, ctx, scope, codec)._1}").getOrElse("")
      val c     = codec.orElse(branches.headOption.collect { case (_, Expr.Value(v)) => v }.flatMap(SqlQueryCompiler.codecOfValue))
      (s"case${whens.mkString}$other end", c)
    case Expr.Aggregate(fn, None, _) => (s"$fn(*)", Some(Codec.Int8))
    case Expr.Aggregate(fn, Some(a), distinct) =>
      val (s, c) = expr(a, ctx, scope, None)
      val codec = fn match
        case "count"        => Some(Codec.Int8)
        case "sum" | "avg"  => Some(Codec.Numeric)
        case _              => c
      (s"$fn(${if distinct then "distinct " else ""}$s)", codec)
    case Expr.Function(name, args, sqlType) =>
      (args.map(a => expr(a, ctx, scope, None)._1).mkString(s"$name(", ", ", ")"), Some(Codec.ofSqlType(sqlType)))
    case Expr.Key(slot) =>
      val (m, a) = ctx.source(slot)
      (s"$a.${m.id.quoted}", Some(m.id.codec))
    case Expr.Raw(f, sqlType) => (fragment(f, ctx), Some(Codec.ofSqlType(sqlType)))
    case Expr.Op(op, l, r) =>
      val (ls, lc) = expr(l, ctx, scope, typeOf)
      val (rs, rc) = expr(r, ctx, scope, lc.orElse(typeOf))
      (s"($ls $op $rs)", lc.orElse(rc))
    case Expr.Tuple(items) =>
      (jsonArray(items.map(a => expr(a, ctx, scope, None)._1)), None)
    case Expr.Window(fn, args, partition, order) =>
      val as = args.map(a => expr(a, ctx, scope, None))
      val ps = partition.map(p => expr(p, ctx, scope, None)._1)
      val os = order.map { s => s"${expr(s.e, ctx, scope, None)._1} ${if s.ascending then "asc" else "desc"}" }
      val over = (if ps.isEmpty then Nil else Seq(ps.mkString("partition by ", ", ", ""))) ++
        (if os.isEmpty then Nil else Seq(os.mkString("order by ", ", ", "")))
      val codec = fn match
        case "lag" | "lead" => as.head._2.map(c => new Codec.Optional(c))
        case _              => Some(Codec.Int8)
      (s"$fn(${as.map(_._1).mkString(", ")}) over (${over.mkString(" ")})", codec)

  /** Items of one type, each compiled once: those with a column first, whose codec types the bound values among them
    * (1.1, WP22; `coalesce`, `greatest`). Answers the SQL in the items' order and the first column's codec.
    */
  private def typedItems(items: Vector[Expr[?]], ctx: Ctx, scope: Scope, typeOf: Option[Codec]): (Vector[String], Option[Codec]) =
    val sqls  = new Array[String](items.size)
    var first = Option.empty[Codec]
    for (x, k) <- items.zipWithIndex if !x.isInstanceOf[Expr.Value[?]] do
      val (s, c) = expr(x, ctx, scope, typeOf)
      sqls(k) = s
      if first.isEmpty then first = c
    val codec = first.orElse(typeOf)
    for (x, k) <- items.zipWithIndex if x.isInstanceOf[Expr.Value[?]] do sqls(k) = expr(x, ctx, scope, codec)._1
    (sqls.toVector, codec)

  /** The column of a localized member (8.2), refused for any other (1.1, WP22, G6). */
  private def localizedColumn(c: Captured[?], ctx: Ctx, scope: Scope, what: String): Column =
    val col = column(c, ctx, scope)
    if !col.column.localized then throw new MappingException(s"${c.path.render}: $what is for @Localized members (8.2, WP22)")
    col

  private def pred(p: Pred, ctx: Ctx, scope: Scope): String = p match
    case Pred.InSub(e, sub) =>
      val (s, _) = expr(e, ctx, scope, None)
      val m = root.mapping.of(sub.root)
      if !m.isRoot then throw new MappingException(s"${sub.root.name}: a subquery is over a root class (7.3)")
      s"$s in (${sibling(m).idsSelect(sub.preds, ctx.params)})"
    case Pred.Cmp(l, op, r) =>
      l match
        case _: Expr.Value[?] =>
          val (rs, rc) = expr(r, ctx, scope, None)
          val (ls, _)  = expr(l, ctx, scope, rc)
          s"$ls $op $rs"
        case _ =>
          val (ls, lc) = expr(l, ctx, scope, None)
          val (rs, _)  = expr(r, ctx, scope, lc)
          s"$ls $op $rs"
    case Pred.Like(e, pattern, ci) =>
      val (s, _) = expr(e, ctx, scope, None)
      like(s, ctx.param(pattern, "text"), ci)
    case Pred.IsNull(e, negated) =>
      val (s, _) = expr(e, ctx, scope, None)
      s"$s is ${if negated then "not " else ""}null"
    case Pred.In(e, values) =>
      val (s, c) = expr(e, ctx, scope, None)
      val codec = c.getOrElse(throw new MappingException("isIn on an expression without a column type"))
      among(s, codec, values.map(codec.encode).toVector, (v, t) => ctx.param(v, t))
    case Pred.Holds(a, v) =>
      val (s, c) = expr(a, ctx, scope, None)
      val element = c.map(Codec.underlying) match
        case Some(arr: Codec.ArrayOf) => arr.element
        case _ => throw new MappingException("holds is for a set or list of values, an array column (3.4)")
      arrayHolds(s, ctx.param(text(element.encode(v)), element.sqlType))
    case Pred.TypeIs(Expr.Path(c), types) =>
      val (m, a) = entityAt(c, ctx, scope)
      discriminated(m, a, types, c.path.render)
    case Pred.AsVariant(Expr.Path(c), variant, inner) =>
      val (m, a) = entityAt(c, ctx, scope)
      val is     = discriminated(m, a, Vector(variant), c.path.render)
      val v      = root.mapping.of(variant.asInstanceOf[com.anjunar.scalaee.reflection.ClassDescriptor[?]])
      val saved  = ctx.scope
      val cond   = innerScope(inner) match
        case Some(sc) =>
          ctx.bases = (sc, v, a) :: ctx.bases
          try pred(inner, ctx, scope) finally ctx.bases = ctx.bases.tail
        case None => pred(inner, ctx, scope)
      ctx.scope = saved
      s"($is and $cond)"
    case _: Pred.TypeIs | _: Pred.AsVariant => throw new MappingException("isA and as take a path to an entity (7.2)")
    case Pred.ExistsIn(desc, sc, inner) =>
      // a correlated subquery (1.1, WP22, G4): the lambda's paths start at the other root, every other at this query
      val m = root.mapping.of(desc.asInstanceOf[com.anjunar.scalaee.reflection.ClassDescriptor[?]])
      if !m.isRoot then throw new MappingException(s"${desc.name}: existsIn is over a root class (7.3)")
      val a   = ctx.alias()
      val sub = new Scope(Some(scope))
      sub.from += s"${m.quotedTable} $a"
      sub.links ++= conds(m, a)
      ctx.bases = (sc, m, a) :: ctx.bases
      val cond = try pred(inner, ctx, sub) finally ctx.bases = ctx.bases.tail
      val joins = sub.joins.values.map(_._2).filter(_.nonEmpty)
      s"exists (select 1 from ${sub.from.mkString(" cross join ")}${joins.map(" " + _).mkString} where ${(sub.links :+ cond).mkString(" and ")})"
    case Pred.TextMatch(e, kind, text, ci) =>
      val (s, _) = expr(e, ctx, scope, None)
      val literal = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
      val pattern = kind match
        case "prefix" => literal + "%"
        case "suffix" => "%" + literal
        case "infix"  => "%" + literal + "%"
        case other    => throw new IllegalArgumentException(s"a text match is prefix, suffix or infix, not $other")
      like(s, ctx.param(pattern, "text"), ci) + " escape '\\'"
    case Pred.InSomeLocale(Expr.Path(c), inner) =>
      val col = localizedColumn(c, ctx, scope, "inSomeLocale")
      val x   = ctx.alias()
      ctx.localeValues = (s"$x.value", Codec.underlying(col.column.codec)) :: ctx.localeValues
      val cond = try pred(inner, ctx, scope) finally ctx.localeValues = ctx.localeValues.tail
      s"exists (select 1 from ${localeEntries(s"${col.alias}.${col.column.quoted}", x)} where $cond)"
    case Pred.Raw(f)    => s"(${fragment(f, ctx)})"
    case Pred.And(a, b) => s"(${pred(a, ctx, scope)} and ${pred(b, ctx, scope)})"
    case Pred.Or(a, b)  => s"(${pred(a, ctx, scope)} or ${pred(b, ctx, scope)})"
    case Pred.Not(a)    => s"not (${pred(a, ctx, scope)})"
    case Pred.Exists(inner) =>
      val sub  = new Scope(Some(scope))
      val cond = pred(inner, ctx, sub)
      if sub.from.isEmpty then throw new MappingException("exists(…) needs a path through an owned collection (each)")
      val joins = sub.joins.values.map(_._2).filter(_.nonEmpty)
      s"exists (select 1 from ${sub.from.mkString(" cross join ")}${joins.map(" " + _).mkString} where ${(sub.links :+ cond).mkString(" and ")})"

  /** The condition that the entity of `m` at `a` is one of `types` or a subclass (3.5; 1.1, WP15). */
  private def discriminated(m: EntityMapping, a: String, types: Vector[com.anjunar.scalaee.reflection.ClassDescriptor[?]], where: String): String =
    val base = m.base
    val column = base.discriminatorColumn.getOrElse(
      throw new MappingException(s"$where: ${m.descriptor.name} is not in a single-table hierarchy (3.5); isA has nothing to test"))
    val values = types.flatMap { d =>
      val t = root.mapping.of(d.asInstanceOf[com.anjunar.scalaee.reflection.ClassDescriptor[?]])
      if !(t.base eq base) then throw new MappingException(s"$where: ${d.name} is not a class of ${base.descriptor.name}'s hierarchy (3.5)")
      base.variants.filter(v => v.descriptor.isSubclassOf(d)).flatMap(_.discriminatorValue)
    }.distinct
    if values.isEmpty then "false"
    else s"$a.${quote(column)} in (${values.map(v => "'" + v.replace("'", "''") + "'").mkString(", ")})"

  /** The scope of the first path an `as` condition captures: its lambda's. */
  private def innerScope(p: Pred): Option[PathScope] =
    def ofExpr(e: Expr[?]): Option[PathScope] = e match
      case Expr.DatePart(_, x)         => ofExpr(x)
      case Expr.Extreme(_, as)         => as.iterator.flatMap(ofExpr).nextOption()
      case Expr.Locales(x)             => ofExpr(x)
      case Expr.Translations(x)        => ofExpr(x)
      case Expr.EntityRef(x)           => ofExpr(x)
      case Expr.SpaceOf(x)             => ofExpr(x)
      case Expr.Similarity(a, b)       => ofExpr(a).orElse(ofExpr(b))
      case Expr.Op(_, l, r)            => ofExpr(l).orElse(ofExpr(r))
      case Expr.Path(c)                => Some(c.scope)
      case Expr.InLocale(Expr.Path(c), _) => Some(c.scope)
      case Expr.Aggregate(_, a, _)     => a.flatMap(ofExpr)
      case Expr.Function(_, as, _)     => as.iterator.flatMap(ofExpr).nextOption()
      case Expr.Coalesce(as)           => as.iterator.flatMap(ofExpr).nextOption()
      case Expr.Concat(as)             => as.iterator.flatMap(ofExpr).nextOption()
      case Expr.Cast(x, _)             => ofExpr(x)
      case Expr.Cardinality(x)         => ofExpr(x)
      case Expr.Case(bs, f)            => bs.iterator.flatMap((p, x) => innerScope(p).orElse(ofExpr(x))).nextOption().orElse(f.flatMap(ofExpr))
      case _                           => None
    p match
      case Pred.Cmp(l, _, r)       => ofExpr(l).orElse(ofExpr(r))
      case Pred.Like(e, _, _)      => ofExpr(e)
      case Pred.IsNull(e, _)       => ofExpr(e)
      case Pred.In(e, _)           => ofExpr(e)
      case Pred.Holds(e, _)        => ofExpr(e)
      case Pred.And(a, b)          => innerScope(a).orElse(innerScope(b))
      case Pred.Or(a, b)           => innerScope(a).orElse(innerScope(b))
      case Pred.Not(a)             => innerScope(a)
      case Pred.Exists(a)          => innerScope(a)
      case Pred.TypeIs(e, _)       => ofExpr(e)
      case Pred.AsVariant(e, _, _) => ofExpr(e)
      case Pred.Raw(_)             => None
      case Pred.InSub(e, _)        => ofExpr(e)
      case Pred.TextMatch(e, _, _, _) => ofExpr(e)
      case Pred.InSomeLocale(e, c) => ofExpr(e).orElse(innerScope(c))
      case Pred.ExistsIn(_, sc, c) =>
        // the subquery's own paths are not the outer lambda's: look past them
        innerScope(c).filterNot(_ eq sc)

  /** A `sql"…"` fragment (7.3): its arguments bound as untyped parameters, which PostgreSQL types from the context. */
  private def fragment(f: Fragment, ctx: Ctx): String =
    checkSpaces(f)
    val b = new StringBuilder(f.parts.head)
    for (arg, part) <- f.args.zip(f.parts.tail) do
      ctx.params += Fragment.text(arg)
      b.append(placeholder(ctx.params.size)).append(part)
    b.toString

  /** A fragment inside a query cannot declare its sources, so one that reads a space-scoped table is refused (8.1.1): its
    * rows would be every space's. The ORM's own (a policy's condition) carries the space's condition itself. A name
    * alone is a column's or an alias's; another table's rows come only through a subquery.
    */
  private def checkSpaces(f: Fragment): Unit =
    val spaced = root.mapping.spaceTables
    if spaced != null && spaced.nn.nonEmpty then
      val text = f.parts.mkString(" ? ")
      if SqlQueryCompiler.Subquery.findFirstIn(text).isDefined && !text.contains(Statements.inSpaceMark) then
        Session.named(text).find(spaced.nn.contains).foreach { t =>
          throw new IllegalArgumentException(s"sql\"…\" inside a query names the space-scoped table $t, whose rows it would read from " +
            "every space; use existsIn, isIn with a query, or Session.rows with .from[…] (8.1.1)")
        }

  private def fromWhere(preds: Seq[Pred], ctx: Ctx, main: Scope): (String, String) =
    val where = preds.map(p => { ctx.scope = null; pred(p, ctx, main) })
    val sources = ctx.extra.zipWithIndex.map((m, k) => s" cross join ${m.quotedTable} s${k + 1}").mkString
    val from  = s"${root.quotedTable} r$sources" + main.joins.values.map(" " + _._2).mkString
    val scoped = conds(root, "r") ++ ctx.extra.zipWithIndex.flatMap((m, k) => conds(m, s"s${k + 1}"))
    val all   = scoped ++ where
    (from, if all.isEmpty then "" else all.mkString(" where ", " and ", ""))

  private def orderBy(sorts: Seq[Sort], ctx: Ctx, main: Scope): Vector[(String, Boolean, Option[Codec])] =
    sorts.map { s => ctx.scope = null; val (e, c) = expr(s.e, ctx, main, None); (e, s.ascending, c) }.toVector

  private def suffix(limit: Option[Int], offset: Option[Int]): String =
    limit.map(n => s" limit $n").getOrElse("") + offset.map(n => s" offset $n").getOrElse("")

  /** Late rows (P2-F1): with a limit, the inner select finds, orders and cuts the roots and carries the order keys as
    * `__k0` …; the outer one builds the JSON rows, whose owned to-one subqueries then run for the kept roots only.
    * Answers the inner select list's keys and the outer order.
    */
  private def late(order: Vector[(String, Boolean, Option[Codec])]): (String, String) =
    val inner = order.zipWithIndex.map { case ((e, _, _), k) => s", $e as __k$k" }.mkString
    val outer = if order.isEmpty then "" else order.zipWithIndex.map { case ((_, a, _), k) => s"r.__k$k ${if a then "asc" else "desc"}" }.mkString(" order by ", ", ", "")
    (inner, outer)

  /** The lock clause of a locking query (1.1, WP15): the root row only, `FOR NO KEY UPDATE` as a save's own lock, so
    * that inserts referring to the root do not wait; "" where the database has no row locks.
    */
  protected def lockClause(wait: com.anjunar.scalaee.orm.LockWait, shared: Boolean): String =
    (if shared then " for share of r" else " for no key update of r") + PostgresDialect.lockWait(wait)

  override def lockedIds(preds: Seq[Pred], sorts: Seq[Sort], limit: Option[Int], offset: Option[Int],
                         wait: com.anjunar.scalaee.orm.LockWait, shared: Boolean): Compiled =
    val ctx  = new Ctx(Vector.empty)
    val main = new Scope(None)
    val order = orderBy(sorts, ctx, main)
    val (from, where) = fromWhere(preds, ctx, main)
    val ob = if order.isEmpty then "" else order.map((e, a, _) => s"$e ${if a then "asc" else "desc"}").mkString(" order by ", ", ", "")
    val key = s"${asText(s"r.${root.id.quoted}")} || ':' || ${asText(s"r.${root.version.get.quoted}")}"
    Compiled(s"select $key from $from$where$ob${suffix(limit, offset)}${lockClause(wait, shared)}", ctx.params.toVector)

  /** Whole roots (7.3): the rows of `Statements.loadRoots`'s shape. */
  def roots(row: String, preds: Seq[Pred], sorts: Seq[Sort], limit: Option[Int], offset: Option[Int],
            extra: Vector[EntityMapping]): Compiled =
    val ctx  = new Ctx(extra)
    val main = new Scope(None)
    val order = orderBy(sorts, ctx, main)
    val (from, where) = fromWhere(preds, ctx, main)
    val ob = if order.isEmpty then "" else order.map((e, a, _) => s"$e ${if a then "asc" else "desc"}").mkString(" order by ", ", ", "")
    if extra.isEmpty && limit.isDefined then
      val (inner, outer) = late(order)
      Compiled(s"select ${asText(row)} from (select r.*$inner from $from$where$ob${suffix(limit, offset)}) r$outer", ctx.params.toVector)
    else if limit.isDefined then
      // late rows for joined sources too (P2-F1): the inner select cuts the sources' ids, the outer joins their rows
      val (inner, _) = late(order)
      val ids   = s"r.${root.id.quoted} as __r" +: extra.zipWithIndex.map((m, k) => s"s${k + 1}.${m.id.quoted} as __s${k + 1}")
      val back  = s" join ${root.quotedTable} r on r.${root.id.quoted} = k.__r" +
        extra.zipWithIndex.map((m, k) => s" join ${m.quotedTable} s${k + 1} on s${k + 1}.${m.id.quoted} = k.__s${k + 1}").mkString
      val outer = if order.isEmpty then "" else order.zipWithIndex.map { case ((_, a, _), k) => s"k.__k$k ${if a then "asc" else "desc"}" }.mkString(" order by ", ", ", "")
      Compiled(s"select ${asText(row)} from (select ${ids.mkString(", ")}$inner from $from$where$ob${suffix(limit, offset)}) k$back$outer", ctx.params.toVector)
    else Compiled(s"select ${asText(row)} from $from$where$ob${suffix(limit, offset)}", ctx.params.toVector)

  /** Whether the dialect has `distinct on` (PostgreSQL); otherwise `distinctRoots` keeps the first row by `row_number()`. */
  protected def nativeDistinctOn: Boolean = true

  override def distinctRoots(row: String, distinct: Seq[Expr[?]], preds: Seq[Pred], sorts: Seq[Sort], limit: Option[Int],
                             offset: Option[Int]): Compiled =
    if distinct.isEmpty then throw new IllegalArgumentException("distinctOn needs at least one expression")
    val ctx   = new Ctx(Vector.empty)
    val main  = new Scope(None)
    val ds    = distinct.map { d => ctx.scope = null; expr(d, ctx, main, None)._1 }
    val order = orderBy(sorts, ctx, main)
    val (from, where) = fromWhere(preds, ctx, main)
    val dcols = ds.zipWithIndex.map((d, i) => s", $d as __d$i").mkString
    val kcols = order.zipWithIndex.map { case ((e, _, _), k) => s", $e as __k$k" }.mkString
    val keys  = ds.indices.map(i => s"r.__d$i asc") ++ order.zipWithIndex.map { case ((_, a, _), k) => s"r.__k$k ${if a then "asc" else "desc"}" }
    val within = order.map((e, a, _) => s"$e ${if a then "asc" else "desc"}")
    if nativeDistinctOn then
      val ob = (ds.map(_ + " asc") ++ within).mkString(" order by ", ", ", "")
      Compiled(s"select ${asText(row)} from (select distinct on (${ds.mkString(", ")}) r.*$dcols$kcols from $from$where$ob" +
        s"${suffix(limit, offset)}) r${keys.mkString(" order by ", ", ", "")}", ctx.params.toVector)
    else
      val over = ds.mkString("partition by ", ", ", "") + (if within.isEmpty then "" else within.mkString(" order by ", ", ", ""))
      Compiled(s"select ${asText(row)} from (select r.*$dcols$kcols, row_number() over ($over) as __rn from $from$where) r" +
        s" where r.__rn = 1${keys.mkString(" order by ", ", ", "")}${suffix(limit, offset)}", ctx.params.toVector)

  override def distinctCount(distinct: Seq[Expr[?]], preds: Seq[Pred]): Compiled =
    if distinct.isEmpty then throw new IllegalArgumentException("distinctOn needs at least one expression")
    val ctx  = new Ctx(Vector.empty)
    val main = new Scope(None)
    val ds   = distinct.map { d => ctx.scope = null; expr(d, ctx, main, None)._1 }
    val (from, where) = fromWhere(preds, ctx, main)
    Compiled(s"select ${asText("count(*)")} from (select distinct ${ds.mkString(", ")} from $from$where) d", ctx.params.toVector)

  /** `count` or `exists` of the roots that match. */
  def count(preds: Seq[Pred], extra: Vector[EntityMapping]): Compiled =
    val ctx  = new Ctx(extra)
    val main = new Scope(None)
    val (from, where) = fromWhere(preds, ctx, main)
    Compiled(s"select ${asText("count(*)")} from $from$where", ctx.params.toVector)

  /** A page of roots by keyset (7.3): the order keys and the id as the last one, so that the order is total; the
    * cursor is the last row's keys. Each row answers `[root row, [keys]]`.
    */
  def page(row: String, preds: Seq[Pred], sorts: Seq[Sort], size: Int, after: Option[Vector[Json]],
           extra: Vector[EntityMapping]): Compiled =
    val ctx   = new Ctx(extra)
    val main  = new Scope(None)
    val order = orderBy(sorts, ctx, main) :+ (s"r.${root.id.quoted}", true, Some(root.id.codec))
    for (e, _, c) <- order if c.exists(_.nullable) do
      throw new MappingException(s"keyset paging needs non-null order keys; $e is nullable (7.3)")
    val (from, where0) = fromWhere(preds, ctx, main)
    val keyset = after.map { keys =>
      if keys.size != order.size then throw new IllegalArgumentException("the cursor belongs to another order")
      val terms = order.indices.map { k =>
        val eq  = (0 until k).map(j => s"${order(j)._1} = ${ctx.param(text(keys(j)), order(j)._3.get.sqlType)}")
        val (e, asc, c) = order(k)
        val cmp = s"$e ${if asc then ">" else "<"} ${ctx.param(text(keys(k)), c.get.sqlType)}"
        (eq :+ cmp).mkString("(", " and ", ")")
      }
      terms.mkString("(", " or ", ")")
    }
    val where = (where0, keyset) match
      case (w, None)              => w
      case ("", Some(k))          => s" where $k"
      case (w, Some(k))           => s"$w and $k"
    val ob   = order.map((e, a, _) => s"$e ${if a then "asc" else "desc"}").mkString(" order by ", ", ", "")
    if extra.isEmpty then
      val (inner, outer) = late(order)
      val keys = jsonArray(order.indices.map(k => s"r.__k$k"))
      Compiled(s"select ${asText(jsonArray(Seq(row, keys)))} from (select r.*$inner from $from$where$ob limit $size) r$outer", ctx.params.toVector)
    else
      val keys = jsonArray(order.map(_._1))
      Compiled(s"select ${asText(jsonArray(Seq(row, keys)))} from $from$where$ob limit $size", ctx.params.toVector)

  /** A projection (7.3): one JSON array per row with the selected expressions; their codecs decode it. */
  def projection(select: Expr[?], preds: Seq[Pred], groups: Seq[Expr[?]], sorts: Seq[Sort], limit: Option[Int],
                 offset: Option[Int], extra: Vector[EntityMapping]): (Compiled, Vector[Option[Codec]]) =
    projectionHaving(select, preds, groups, Nil, sorts, limit, offset, extra)

  override def projectionHaving(select: Expr[?], preds: Seq[Pred], groups: Seq[Expr[?]], having: Seq[Pred], sorts: Seq[Sort],
                                limit: Option[Int], offset: Option[Int], extra: Vector[EntityMapping]): (Compiled, Vector[Option[Codec]]) =
    val ctx  = new Ctx(extra)
    val main = new Scope(None)
    val items = select match
      case Expr.Tuple(xs) => xs
      case one            => Vector(one)
    ctx.joinEach = true // `each` in a projection's expressions joins the elements (1.1, WP22, G7); `where` keeps exists
    val cols = items.map { x => ctx.scope = null; expr(x, ctx, main, None) }
    val gs   = groups.map { g => ctx.scope = null; expr(g, ctx, main, None)._1 }
    val hs   = having.map { h => ctx.scope = null; pred(h, ctx, main) }
    val order = orderBy(sorts, ctx, main)
    ctx.joinEach = false
    val (from, where) = fromWhere(preds, ctx, main)
    val gb = (if gs.isEmpty then "" else gs.mkString(" group by ", ", ", "")) + (if hs.isEmpty then "" else hs.mkString(" having ", " and ", ""))
    val ob = if order.isEmpty then "" else order.map((e, a, _) => s"$e ${if a then "asc" else "desc"}").mkString(" order by ", ", ", "")
    (Compiled(s"select ${asText(jsonArray(cols.map(_._1)))} from $from$where$gb$ob${suffix(limit, offset)}",
      ctx.params.toVector), cols.map(_._2))

  /** A bulk update of the root table (7.3): the version of every row it changes is bumped; answers the count. */
  def update(assigns: Seq[Assign], preds: Seq[Pred], extra: Vector[EntityMapping]): Compiled =
    val ctx  = new Ctx(extra)
    val main = new Scope(None)
    if assigns.isEmpty then throw new IllegalArgumentException("an update needs at least one set(…)")
    val sets = assigns.map { a =>
      ctx.scope = null
      val col = column(a.target.captured, ctx, main)
      if col.alias != "r" then throw new MappingException(s"${a.target.captured.path.render}: a bulk update sets columns of the root's own table")
      if col.column eq root.id then throw new MappingException("a bulk update cannot set the id")
      if root.version.contains(col.column) then throw new MappingException("a bulk update cannot set the version")
      val value = a.value match
        case e: Expr[?] =>
          // an expression over the row being updated, `t` (1.1, WP15, D-S5): its own columns only
          val row   = new Ctx(ctx.extra, ctx.params, rootAlias = "t")
          val local = new Scope(None)
          val s     = expr(e, row, local, Some(col.column.codec))._1
          if local.joins.nonEmpty || row.slots.exists(_ != 0) then throw new MappingException(s"${a.target.captured.path.render}: a bulk update's expression reads the root's own columns")
          s
        case v => ctx.param(text(col.column.codec.encode(v)), col.column.codec.sqlType)
      val q     = col.column.quoted
      // a localized column changes in the session's locale only (8.2)
      if col.column.localized then localizedSet(q, value)
      else s"$q = $value"
    }
    if main.joins.nonEmpty then throw new MappingException("a bulk update sets columns of the root's own table")
    val (from, where) = fromWhere(preds, ctx, main)
    val v = root.version.get.quoted
    counted(s"update ${root.quotedTable} as t set ${sets.mkString(", ")}, $v = t.$v + 1 where t.${root.id.quoted} in " +
      s"(select r.${root.id.quoted} from $from$where)", ctx.params.toVector)

  // ---- the elements of an owned collection (1.1, WP15, D-S5; F-UP12) -----------------------------------------------

  /** The root at `r` and the element at `s1`, linked: the `from` and `where` of an element statement. */
  private def elementSource(coll: CollectionMapping, preds: Seq[Pred], ctx: Ctx, main: Scope): (String, String) =
    val (from, where) = fromWhere(preds, ctx, main)
    val link = s"s1.${quote(coll.ownerColumn)} = r.${root.id.quoted}"
    (from, if where.isEmpty then s" where $link" else s"$where and $link")

  private def elementCtx(coll: CollectionMapping): Ctx =
    if !(coll.owner eq root) then
      throw new MappingException(s"${coll.path}: an element statement is over an owned collection of the root ${root.descriptor.name} itself (7.3)")
    new Ctx(Vector(coll.element))

  override def elementPairs(coll: CollectionMapping, preds: Seq[Pred], sorts: Seq[Sort], limit: Option[Int], offset: Option[Int]): Compiled =
    val ctx   = elementCtx(coll)
    val main  = new Scope(None)
    val order = orderBy(sorts, ctx, main)
    val (from, where) = elementSource(coll, preds, ctx, main)
    val keys  = order.map((e, a, _) => s"$e ${if a then "asc" else "desc"}") ++
      Seq(s"r.${root.id.quoted}", s"s1.${coll.element.id.quoted}")
    Compiled(s"select ${asText(jsonArray(Seq(s"r.${root.id.quoted}", s"s1.${coll.element.id.quoted}")))} from $from$where" +
      keys.mkString(" order by ", ", ", "") + suffix(limit, offset), ctx.params.toVector)

  override def elementUpdate(coll: CollectionMapping, assigns: Seq[Assign], preds: Seq[Pred]): Vector[Compiled] =
    val ctx  = elementCtx(coll)
    val main = new Scope(None)
    val e    = coll.element
    if assigns.isEmpty then throw new IllegalArgumentException("an update needs at least one set(…)")
    val sets = assigns.map { a =>
      ctx.scope = null
      val where = a.target.captured.path.render
      val col   = column(a.target.captured, ctx, main)
      if col.alias != "s1" then throw new MappingException(s"$where: an element update sets columns of the element's own table")
      if col.column eq e.id then throw new MappingException("a bulk update cannot set the id")
      val value = a.value match
        case x: Expr[?] =>
          val row   = new Ctx(ctx.extra, ctx.params, extraAlias = "t")
          val local = new Scope(None)
          val s     = expr(x, row, local, Some(col.column.codec))._1
          if local.joins.nonEmpty || row.slots.exists(_ != 1) then
            throw new MappingException(s"$where: an element update's expression reads the element's own columns")
          s
        case v => ctx.param(text(col.column.codec.encode(v)), col.column.codec.sqlType)
      if col.column.localized then localizedSet(col.column.quoted, value) else s"${col.column.quoted} = $value"
    }
    if main.joins.nonEmpty then throw new MappingException("an element update sets columns of the element's own table")
    val (from, where) = elementSource(coll, preds, ctx, main)
    elementWrite(s"select s1.${e.id.quoted} as e, r.${root.id.quoted} as o from $from$where",
      m => s"update ${e.quotedTable} as t set ${sets.mkString(", ")} where t.${e.id.quoted} in (select e from $m)", ctx.params.toVector)

  override def elementDelete(coll: CollectionMapping, preds: Seq[Pred]): Vector[Compiled] =
    if coll.holding != Holding.Set then
      throw new MappingException(s"${coll.path}: a bulk delete of elements is for an owned set; a list would keep gaps in its positions, a to-one entity is removed by saving its root (7.3)")
    val ctx  = elementCtx(coll)
    val main = new Scope(None)
    val e    = coll.element
    val (from, where) = elementSource(coll, preds, ctx, main)
    elementWrite(s"select s1.${e.id.quoted} as e, r.${root.id.quoted} as o from $from$where",
      m => s"delete from ${e.quotedTable} as t where t.${e.id.quoted} in (select e from $m)", ctx.params.toVector)

  /** An element write: `matched` answers `e` (element id) and `o` (root id); `dml(m)` changes the elements whose ids
    * the relation `m` holds. PostgreSQL does all in one statement, the root versions raised in the same snapshot; a
    * dialect without DML in a common table expression overrides it.
    */
  protected def elementWrite(matched: String, dml: String => String, params: Vector[String | Null]): Vector[Compiled] =
    val v = root.version.get.quoted
    Vector(Compiled(s"with m as ($matched), v as (update ${root.quotedTable} as t set $v = t.$v + 1 where t.${root.id.quoted} in " +
      s"(select o from m)), w as (${dml("m")} returning 1) select count(*)::text from w", params))

  /** The version raise of an element write, for a dialect that runs it as a statement of its own. */
  protected def elementVersions(matched: String, params: Vector[String | Null]): Compiled =
    val v = root.version.get.quoted
    Compiled(s"update ${root.quotedTable} as t set $v = t.$v + 1 where t.${root.id.quoted} in (select o from ($matched) m)", params)

  override def probe(table: String, column: String, tenant: Boolean, id: String): Compiled =
    probe(table, column, tenant, space = false, id)

  override def probe(table: String, column: String, tenant: Boolean, space: Boolean, id: String): Compiled =
    val t = if tenant then s" and ${quote(Statements.TenantColumn)} = ${Statements.Tenant}" else ""
    val s = if space then s" and ${Statements.inSpace(quote(table))}" else ""
    Compiled(s"select 1 from ${quote(table)} where ${quote(column)} = ${cast(1, "uuid")}$t$s limit 1", Vector(paramText(id, "uuid")))

  /** A bulk delete of roots (7.3); their owned rows go by cascade. Answers the count. */
  def delete(preds: Seq[Pred], extra: Vector[EntityMapping]): Compiled =
    val ctx  = new Ctx(extra)
    val main = new Scope(None)
    val (from, where) = fromWhere(preds, ctx, main)
    counted(s"delete from ${root.quotedTable} as t where t.${root.id.quoted} in (select r.${root.id.quoted} from $from$where)", ctx.params.toVector)
