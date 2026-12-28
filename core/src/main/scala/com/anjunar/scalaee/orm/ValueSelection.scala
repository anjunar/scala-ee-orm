package com.anjunar.scalaee.orm

import com.anjunar.scalaee.orm.core.Compiled

/** Execution of typed frontend selections through the ORM's regular query compiler. Source slots, predicates,
  * expressions, sorting and pagination all use the shared query model.
  */
final class ValueSelection private[orm] (base: QueryBase):
  private val sources = base.mapping +: base.extra
  private def alias(slot: Int): String = if slot == 0 then "r" else s"s$slot"

  private def compile(row: String): Compiled =
    base.compiler.roots(row, base.preds, base.sorts, base.lim, base.off, base.extra)

  def rootStatement(slot: Int): Compiled = compile(base.session.rootRow(sources(slot), alias(slot)))

  def root[A](slot: Int, fetches: Vector[Vector[String]] = Vector.empty): Vector[A] =
    val mapping = sources(slot)
    val statement = rootStatement(slot)
    val values =
      if mapping.immutable then
        val loaded = base.session.queryValues(mapping, statement)
        if fetches.isEmpty then loaded else base.session.prefetchReferences(mapping, loaded, fetches)
      else base.session.queryRoots(mapping, statement)
    values.asInstanceOf[Vector[A]]

  def pairStatement(first: Int, second: Int): Compiled =
    val a = base.session.rootRow(sources(first), alias(first))
    val b = base.session.rootRow(sources(second), alias(second))
    compile(base.compiler.pairRow(a, b))

  def pair[A, B](first: Int, second: Int): Vector[(A, B)] =
    base.session.queryValuePairs(sources(first), sources(second), pairStatement(first, second)).asInstanceOf[Vector[(A, B)]]

  def projectionStatement(select: Expr[?]): Compiled = base.projected(select, Vector.empty, Vector.empty)._1
  def project[R](select: Expr[R]): Vector[R] = base.project(select, Vector.empty, Vector.empty)

  def deleteStatement: Compiled =
    if base.lim.isDefined || base.off.isDefined then
      throw new UnsupportedOperationException("a bulk delete does not take limit or offset (7.3)")
    base.compiler.delete(base.preds, base.extra)

  def delete(): Int = base.session.executeBulkDelete(base.mapping, deleteStatement)

  def updateStatement(assigns: Vector[Assign]): Compiled =
    if base.lim.isDefined || base.off.isDefined then
      throw new UnsupportedOperationException("a bulk update does not take limit or offset (7.3)")
    base.compiler.update(assigns, base.preds, base.extra)

  def update(assigns: Vector[Assign]): Int = base.session.executeBulkUpdate(base.mapping, updateStatement(assigns))

  def count: Long =
    val size = math.max(0L, base.session.queryCount(base.compiler.count(base.preds, base.extra)) - base.off.getOrElse(0))
    base.lim.fold(size)(limit => math.min(size, limit.toLong))
