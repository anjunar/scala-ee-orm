package com.anjunar.scalaee.orm.core

/** The roots that have a space (docs/ARCHITECTURE.md 8.1.1) in the order in which their rows can go, and the statements
  * that empty a whole space.
  */
private[orm] final class SpaceOrder(all: Vector[EntityMapping]):
  import SpaceOrder.*

  /** What in the aggregates of a root refers to a root: a column of its own table, or the rows of a table below it. */
  private final class Reference(val from: EntityMapping, val to: String, val table: String, val column: Option[ColumnMapping]):
    /** Its row cannot stay without it, and does not go with what it names. */
    def required: Boolean = column.exists(c => !nullable(from, c) && !cascades(c))

  private val references: Vector[Reference] =
    val tables = all.map(_.table).toSet
    def target(m: EntityMapping, c: ColumnMapping): Option[String] =
      (Codec.underlying(c.codec) match
        case r: Codec.Reference => Some(r.target)
        case _                  => c.references.map(_._1)).map(m.mapping.of(_).rootMapping.table)
    val found =
      for m <- all yield
        m.columns.flatMap(c => target(m, c).map(new Reference(m, _, m.table, Some(c)))) ++
          m.tree.map(_.element).flatMap(e => e.columns.flatMap(c => target(m, c)).distinct.map(new Reference(m, _, e.table, None))) ++
          m.linkTree.map(l => new Reference(m, l.target.rootMapping.table, l.table, None))
    found.flatten.filter(r => tables(r.to))

  /** Each before those it refers to. In a circle the first by its table that no required reference in it names. */
  val roots: Vector[EntityMapping] =
    val out  = Vector.newBuilder[EntityMapping]
    var left = all
    while left.nonEmpty do
      val open  = left.map(_.table).toSet
      val pairs = references.filter(r => open(r.from.table) && open(r.to)).map(r => r.from.table -> r.to).filter(_ != _).distinct
      val to    = pairs.groupMap(_._1)(_._2)
      val from  = pairs.groupMap(_._2)(_._1)
      // referred to by nobody, or only by those of its own circle
      val first = left.filter(m => reached(m.table, from).subsetOf(reached(m.table, to)))
      def named(m: EntityMapping) = references.exists(r => r.to == m.table && r.from.table != m.table && open(r.from.table) && r.required)
      val next  = first.find(!named(_)).getOrElse(first.head)
      out += next
      left = left.filterNot(_ eq next)
    out.result()

  /** Empties a space: what stands in the way of the order goes first, then root after root with what it owns. */
  val emptying: Vector[Step] =
    val at = roots.iterator.map(_.table).zipWithIndex.toMap
    // before the roots of their own table too: PostgreSQL may look at such a reference before its row went with the owner
    val below = references.filter(r => r.column.isEmpty && at(r.from.table) >= at(r.to)).map(r => r.from -> r.table).distinct
    val empty = roots.flatMap { m =>
      val columns = references.filter(r => (r.from eq m) && at(m.table) > at(r.to)).flatMap(_.column).filter(c => nullable(m, c) && !cascades(c)).map(_.quoted)
      Option.when(columns.nonEmpty)(Step(
        s"update ${m.quotedTable} as t set ${columns.map(c => s"$c = null").mkString(", ")} where ${scope(m)} and " +
          columns.map(c => s"t.$c is not null").mkString("(", " or ", ")"), roots = false))
    }
    below.map((m, table) => Step(s"delete from ${Mapping.quote(table)} as t where ${scope(m)}", roots = false)) ++ empty ++
      roots.map(m => Step(s"delete from ${m.quotedTable} as t where ${scope(m)}", roots = true))

private[orm] object SpaceOrder:
  /** A statement that takes from a space; whether what it deletes are roots. */
  final case class Step(sql: String, roots: Boolean)

  private def scope(m: EntityMapping): String              = Statements.inScope(m, "t").mkString(" and ")
  private def cascades(c: ColumnMapping): Boolean          = c.references.exists(_._2)
  private def nullable(m: EntityMapping, c: ColumnMapping): Boolean =
    (c.codec.nullable && !c.required) || !m.ownsColumn(c.column)

  /** Every table that leads from `start` along `edges`, at any distance; `start` itself only where a circle leads back. */
  private def reached(start: String, edges: Map[String, Vector[String]]): Set[String] =
    def go(open: Vector[String], seen: Set[String]): Set[String] =
      val next = open.flatMap(edges.getOrElse(_, Vector.empty)).distinct.filterNot(seen)
      if next.isEmpty then seen else go(next, seen ++ next)
    go(Vector(start), Set.empty)
