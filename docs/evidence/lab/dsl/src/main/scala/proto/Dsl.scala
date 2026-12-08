package proto

import com.anjunar.scalaee.property.Property
import java.time.Instant
import java.util.{IdentityHashMap, UUID}
import scala.collection.mutable.ListBuffer

// =====================================================================================================================
// E-O7. A typed query DSL over property-based entities WITHOUT macros and WITHOUT generated code.
//
// The idea: an alias of a query is a real instance of the entity class, created by the ORM. Its property holders are
// objects with identity; `o.status` hands the holder to the DSL, and the query maps holder identity to a column.
// Everything below `Table` is a stand-in for what Scala EE Reflection and the property resolution engine supply.
// =====================================================================================================================

// ---- 1. the application's model: plain classes, real Property members ---------------------------------------------
enum Status:
  case open, closed

sealed trait Ref[T]:
  def id: UUID
object Ref:
  final case class Id[T](id: UUID)               extends Ref[T]
  final case class Loaded[T](id: UUID, value: T) extends Ref[T]

final class Customer:
  val id   = Property(UUID.randomUUID())
  val name = Property("")

final class Order:
  val id        = Property(UUID.randomUUID())
  val version   = Property(-1)
  val status    = Property(Status.open)
  val note      = Property(Option.empty[String])
  val createdAt = Property(Instant.EPOCH)
  val customer  = Property[Ref[Customer]](Ref.Id(new UUID(0L, 0L)))

// ---- 2. stand-in for the mapping model (Reflection + resolution engine in the real thing) ----------------------------
final case class Column[E](name: String, holder: E => AnyRef, sqlType: String)
final case class Table[E](name: String, create: () => E, columns: List[Column[E]])

given Table[Customer] = Table[Customer]("customers", () => new Customer, List(
  Column[Customer]("id", _.id, "uuid"), Column[Customer]("name", _.name, "text")))

given Table[Order] = Table[Order]("orders", () => new Order, List(
  Column[Order]("id", _.id, "uuid"), Column[Order]("version", _.version, "int4"),
  Column[Order]("status", _.status, "text"), Column[Order]("note", _.note, "text"),
  Column[Order]("created_at", _.createdAt, "timestamptz"), Column[Order]("customer_id", _.customer, "uuid")))

// ---- 3. expressions --------------------------------------------------------------------------------------------------
sealed trait Expr[T]
object Expr:
  final case class Col[T](holder: AnyRef)                             extends Expr[T]
  final case class Param[T](value: Any)                               extends Expr[T]
  final case class Bin[T](left: Expr[?], op: String, right: Expr[?])  extends Expr[T]
  final case class Raw[T](sql: String)                                extends Expr[T]

final case class Sort(expr: Expr[?], descending: Boolean)

// The operators live on the INVARIANT Property[T]: `o.status === 5` must not compile.
extension [T](p: Property[T])
  def ===(v: T): Expr[Boolean]                  = Expr.Bin(Expr.Col(p), "=", Expr.Param(v))
  def <(v: T): Expr[Boolean]                    = Expr.Bin(Expr.Col(p), "<", Expr.Param(v))
  def sameAs(other: Property[T]): Expr[Boolean] = Expr.Bin(Expr.Col(p), "=", Expr.Col(other))
  def asc: Sort                                 = Sort(Expr.Col(p), descending = false)
  def desc: Sort                                = Sort(Expr.Col(p), descending = true)

extension (p: Property[String]) def like(pattern: String): Expr[Boolean] = Expr.Bin(Expr.Col(p), "like", Expr.Param(pattern))

extension [T](p: Property[Option[T]]) def isEmpty: Expr[Boolean] = Expr.Bin(Expr.Col(p), "is", Expr.Raw("null"))

extension (a: Expr[Boolean])
  def &&(b: Expr[Boolean]): Expr[Boolean] = Expr.Bin(a, "and", b)
  def ||(b: Expr[Boolean]): Expr[Boolean] = Expr.Bin(a, "or", b)

val count: Expr[Long] = Expr.Raw("count(*)")

// ---- 4. row types: a tuple of properties and expressions becomes a tuple of their values ------------------------------
type Value[X] = X match
  case Property[a] => a
  case Expr[a]     => a
type Row[R <: Tuple] = Tuple.Map[R, Value]

// ---- 5. queries ------------------------------------------------------------------------------------------------------
final class Scope:
  private val columns = new IdentityHashMap[AnyRef, (String, String)]()
  private var counter = 0

  def alias[E](using table: Table[E]): (E, String) =
    val instance = table.create()
    val name     = s"t$counter"
    counter += 1
    table.columns.foreach(c => columns.put(c.holder(instance), (s"$name.${c.name}", c.sqlType)))
    (instance, name)

  def column(holder: AnyRef): (String, String) =
    val c = columns.get(holder)
    if c == null then throw IllegalArgumentException("not a persistent member of an alias of this query")
    c

final class Projection[T](val sql: String, val params: List[String | Null])

final class Query[A] private (
    scope: Scope, root: A, from: String, joins: List[String], predicates: List[Expr[Boolean]],
    groups: List[Expr[?]], sorts: List[Sort], lim: Option[Int]):

  def where(f: A => Expr[Boolean]): Query[A] = Query(scope, root, from, joins, predicates :+ f(root), groups, sorts, lim)
  def orderBy(f: A => Sort): Query[A]        = Query(scope, root, from, joins, predicates, groups, sorts :+ f(root), lim)
  def groupBy(f: A => Property[?]): Query[A] = Query(scope, root, from, joins, predicates, groups :+ Expr.Col(f(root)), sorts, lim)
  def limit(n: Int): Query[A]                = Query(scope, root, from, joins, predicates, groups, sorts, Some(n))

  /** An explicit join along a reference: the lambda picks the reference's holder, the result adds an alias. */
  def join[B](f: A => Property[Ref[B]])(using table: Table[B]): Query[(A, B)] =
    val (b, name) = scope.alias[B]
    val fk        = scope.column(f(root))._1
    Query(scope, (root, b), from, joins :+ s"join ${table.name} $name on $name.id = $fk", predicates, groups, sorts, lim)

  def select[R <: Tuple](f: A => R): Projection[Row[R]] =
    val params = ListBuffer.empty[String | Null]
    def text(v: Any): String | Null = v match
      case None       => null
      case Some(x)    => text(x)
      case r: Ref[?]  => r.id.toString
      case x          => x.toString
    def sqlType(e: Expr[?]): String = e match
      case Expr.Col(h) => scope.column(h)._2
      case _           => ""
    def render(e: Expr[?], cast: String = ""): String = e match
      case Expr.Col(h)   => scope.column(h)._1
      case Expr.Raw(s)   => s
      case Expr.Param(v) => params += text(v); if cast.isEmpty then "?" else s"?::$cast"
      case Expr.Bin(l, op, r) =>
        if op == "and" || op == "or" then s"(${render(l)} $op ${render(r)})"
        else s"${render(l, sqlType(r))} $op ${render(r, sqlType(l))}"
    val selected = f(root).productIterator.toList.map {
      case p: Property[?] => scope.column(p)._1
      case e: Expr[?]     => render(e)
      case other          => throw IllegalArgumentException("not selectable: " + other)
    }
    val sql = StringBuilder(s"select json_build_array(${selected.mkString(", ")})::text from $from")
    joins.foreach(j => sql.append(" ").append(j))
    if predicates.nonEmpty then sql.append(" where ").append(predicates.map(render(_)).mkString(" and "))
    if groups.nonEmpty then sql.append(" group by ").append(groups.map(render(_)).mkString(", "))
    if sorts.nonEmpty then sql.append(" order by ").append(sorts.map(s => render(s.expr) + (if s.descending then " desc" else "")).mkString(", "))
    lim.foreach(n => sql.append(s" limit $n"))
    Projection[Row[R]](sql.toString, params.toList)

object Query:
  def from[E](using table: Table[E]): Query[E] =
    val scope     = Scope()
    val (e, name) = scope.alias[E]
    new Query(scope, e, s"${table.name} $name", Nil, Nil, Nil, Nil, None)

// ---- 6. the demonstration --------------------------------------------------------------------------------------------
@main def demo(): Unit =
  import scala.compiletime.testing.typeCheckErrors

  // (a) one alias, typed predicates, a typed row: the ascription is checked by the compiler
  val p1: Projection[(UUID, Status, Option[String], Instant)] =
    Query.from[Order]
      .where(o => o.status === Status.open && o.createdAt < Instant.parse("2026-01-01T12:00:00Z"))
      .orderBy(o => o.createdAt.desc)
      .limit(3)
      .select(o => (o.id, o.status, o.note, o.createdAt))

  // (b) an explicit join along a reference, grouping, an aggregate
  val p2: Projection[(String, Long)] =
    Query.from[Order]
      .join(o => o.customer)
      .where((o, c) => c.name.like("customer 12%") && o.status === Status.closed && o.note.isEmpty)
      .groupBy((o, c) => c.name)
      .orderBy((o, c) => c.name.asc)
      .limit(3)
      .select((o, c) => (c.name, count))

  println("(a) " + p1.sql + "\n    params " + p1.params)
  println("(b) " + p2.sql + "\n    params " + p2.params)

  // (c) what must NOT compile
  println("(c) rejected by the compiler:")
  println("    o.status === 5                       -> " + typeCheckErrors("Query.from[Order].where(o => o.status === 5)").map(_.message.linesIterator.next()).headOption)
  println("    o.name (no such member)              -> " + typeCheckErrors("Query.from[Order].where(o => o.name === \"x\")").map(_.message.linesIterator.next()).headOption)
  println("    row ascribed with a wrong type       -> " + typeCheckErrors("val p: Projection[(java.util.UUID, String)] = Query.from[Order].select(o => (o.id, o.status))").map(_.message.linesIterator.next()).headOption)
  println("    join along a non-reference           -> " + typeCheckErrors("Query.from[Order].join(o => o.status)").map(_.message.linesIterator.next()).headOption)

  // (d) a holder that belongs to no alias of the query is refused when the statement is built
  val stray = new Order
  val refused =
    try { Query.from[Order].where(o => stray.status === Status.open).select(o => Tuple1(o.id)); "accepted?!" }
    catch case e: IllegalArgumentException => "IllegalArgumentException: " + e.getMessage
  println("(d) a property of an object that is no alias -> " + refused)

  // (e) Ref and the property core: equal writes are suppressed, resolving a reference in place is one event
  val c      = new Customer
  val holder = Property[Ref[Customer]](Ref.Id(c.id.get))
  var events = 0
  holder.onChange((_, _) => events += 1)
  holder.set(Ref.Id(c.id.get))
  val afterEqualWrite = events
  holder.set(Ref.Loaded(c.id.get, c))
  println(s"(e) events after an equal write: $afterEqualWrite; after resolving the reference in place: $events; id unchanged: ${holder.get.id == c.id.get}")

  // (f) cost of building a statement, alias instances included (crude: no JMH)
  var sink = 0
  def build(): Int =
    Query.from[Order].join(o => o.customer)
      .where((o, c) => c.name.like("customer 12%") && o.status === Status.closed)
      .select((o, c) => (o.id, c.name)).sql.length
  var i = 0
  while i < 200000 do { sink += build(); i += 1 }
  val t0 = System.nanoTime()
  i = 0
  while i < 200000 do { sink += build(); i += 1 }
  println(f"(f) building and rendering a two-alias query: ${(System.nanoTime() - t0) / 200000.0 / 1000}%.2f us each (sink $sink)")

  // (g) PostgreSQL accepts the statements and returns one JSON array per row
  val conn = java.sql.DriverManager.getConnection("jdbc:postgresql://127.0.0.1:54329/lab", "postgres", "")
  try
    for (label, p) <- List("(a)" -> (p1.sql, p1.params), "(b)" -> (p2.sql, p2.params)) do
      val ps = conn.prepareStatement(p._1)
      p._2.zipWithIndex.foreach((v, n) => ps.setString(n + 1, v))
      val rs = ps.executeQuery()
      println(s"(g) rows of $label:")
      while rs.next() do println("      " + rs.getString(1))
      ps.close()
  finally conn.close()
