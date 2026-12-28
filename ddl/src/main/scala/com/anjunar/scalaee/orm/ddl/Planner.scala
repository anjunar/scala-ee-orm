package com.anjunar.scalaee.orm.ddl

import com.anjunar.scalaee.orm.core.{ColumnDef, ConstraintDef, ConstraintKind, IndexDef, SchemaDef, TableDef}

/** How much a change risks (14.6, after `hibernate-ddl-manager`): `Safe` adds; `Locking` changes what exists without
  * losing data; `Destructive` loses data and needs an approval.
  */
enum Risk:
  case Safe, Locking, Destructive

/** One change of a migration, in the names of the target where it has them. `table` is the table's name after the
  * migration's renames.
  */
sealed trait Op:
  def risk: Risk
  def table: String
  /** What an approval names (`drop:orders.note`), for a destructive change. */
  def approval: Option[String] = None
  def describe: String

object Op:
  final case class CreateTable(t: TableDef) extends Op:
    def risk = Risk.Safe; def table = t.name; def describe = s"create table ${t.name}"
  final case class DropTable(table: String) extends Op:
    def risk = Risk.Destructive; override def approval = Some(s"drop:$table"); def describe = s"drop table $table"
  final case class RenameTable(from: String, table: String) extends Op:
    def risk = Risk.Locking; def describe = s"rename table $from to $table"
  final case class AddColumn(table: String, c: ColumnDef) extends Op:
    /** A required column without a default needs a table without rows, or a backfill (later). */
    def risk = Risk.Safe; def describe = s"add column $table.${c.name} ${c.sqlType}${if c.nullable then "" else " not null"}"
  final case class DropColumn(table: String, column: String) extends Op:
    def risk = Risk.Destructive; override def approval = Some(s"drop:$table.$column"); def describe = s"drop column $table.$column"
  final case class RenameColumn(table: String, from: String, column: String) extends Op:
    def risk = Risk.Locking; def describe = s"rename column $table.$from to $column"
  /** A widening ([[Planner.widening]]); any other change of type is refused (`Planner.refusals`). */
  final case class ChangeType(table: String, column: String, from: String, to: String) extends Op:
    def risk = Risk.Locking; def describe = s"change type of $table.$column from $from to $to"
  final case class SetNotNull(table: String, column: String) extends Op:
    def risk = Risk.Locking; def describe = s"set not null $table.$column"
  final case class DropNotNull(table: String, column: String) extends Op:
    def risk = Risk.Locking; def describe = s"drop not null $table.$column"
  final case class SetDefault(table: String, column: String, default: Option[String]) extends Op:
    def risk = Risk.Locking; def describe = s"set default of $table.$column to ${default.getOrElse("none")}"
  final case class AddConstraint(table: String, k: ConstraintDef) extends Op:
    def risk = Risk.Locking; def describe = s"add constraint ${k.name} on $table"
  final case class DropConstraint(table: String, name: String) extends Op:
    def risk = Risk.Locking; def describe = s"drop constraint $name on $table"
  final case class RenameConstraint(table: String, from: String, name: String) extends Op:
    def risk = Risk.Safe; def describe = s"rename constraint $from to $name on $table"
  final case class CreateIndex(table: String, i: IndexDef) extends Op:
    def risk = Risk.Safe; def describe = s"create index ${i.name} on $table"
  final case class DropIndex(table: String, name: String) extends Op:
    def risk = Risk.Locking; def describe = s"drop index $name on $table"
  final case class RenameIndex(table: String, from: String, name: String) extends Op:
    def risk = Risk.Safe; def describe = s"rename index $from to $name on $table"

/** A change the manager does not make: a manual migration, accepted afterwards by the target's fingerprint. */
final case class Refusal(subject: String, reason: String):
  override def toString: String = s"$subject: $reason"

/** The difference between the last applied model and the mapping's (14.6). Tables and columns are matched by their
  * stable id (`@SchemaId`), else by name: a kept id under a new name is a rename, never a drop and an add.
  * Constraints and indexes are matched by definition: the same definition under a new name (a renamed table) is a
  * rename. Order: drops of constraints and indexes, renames, new tables, new columns, types, nullability, defaults,
  * new constraints (foreign keys last), indexes, then the drops of columns and tables.
  */
object Planner:

  final case class Plan(ops: Vector[Op], refusals: Vector[Refusal]):
    def isEmpty: Boolean = ops.isEmpty && refusals.isEmpty

  private def key(id: Option[String], name: String): String = id.fold("name:" + name)("id:" + _)

  /** The previous items by key. An item without a stable id (one of a schema another tool made, adopted by
    * `DdlManager.adoptLive`, WP18) takes the key of the target's item of its name whose id no previous item has: the
    * same table or column, not a new one.
    */
  private def keyed[A](prev: Vector[A], target: Vector[A], id: A => Option[String], name: A => String): Map[String, A] =
    val prevIds = prev.flatMap(id).toSet
    prev.map { p =>
      val k = id(p) match
        case Some(i) => "id:" + i
        case None =>
          target.find(t => name(t) == name(p) && id(t).exists(i => !prevIds(i))).fold(key(None, name(p)))(t => key(id(t), name(t)))
      k -> p
    }.toMap

  /** The widenings of the mapping's types, each keeping every stored value: `integer` to `bigint` (`Int` to `Long`);
    * since 1.1 (WP13) a sized text to a longer one or to `text`, a sized decimal to one of the same scale and no less
    * precision or to `numeric`. A narrowing (to a size, or a smaller one) is refused: a manual migration.
    */
  def widening(from: String, to: String): Boolean = (from, to) match
    case ("integer", "bigint")                     => true
    case (Planner.Varchar(a), "text")              => true
    case (Planner.Varchar(a), Planner.Varchar(b))  => b.toInt > a.toInt
    case (Planner.Decimal(_, _), "numeric")        => true
    case (Planner.Decimal(p, s), Planner.Decimal(q, r)) => s == r && q.toInt > p.toInt
    case _                                         => false

  private val Varchar = """character varying\((\d+)\)""".r
  private val Decimal = """numeric\((\d+),(\d+)\)""".r

  def apply(previous: SchemaDef, target: SchemaDef): Plan =
    val ops      = Vector.newBuilder[Op]
    val refusals = Vector.newBuilder[Refusal]
    val before   = keyed[TableDef](previous.tables, target.tables, _.id, _.name)
    val after    = target.tables.map(t => key(t.id, t.name) -> t).toMap

    // name maps: the previous table name -> the target's, per table its column renames
    val tableRename = (for (k, t) <- after; p <- before.get(k) if p.name != t.name yield p.name -> t.name).toMap
    def renamedTable(n: String): String = tableRename.getOrElse(n, n)

    val dropsFk, dropsK, renames, creates, adds, types, nulls, defaults, addK, addFk, idx, dropsC, dropsT =
      Vector.newBuilder[Op]

    for (k, t) <- after.toVector.sortBy(_._2.name) do
      before.get(k) match
        case None => creates += Op.CreateTable(t)
        case Some(p) =>
          if p.name != t.name then renames += Op.RenameTable(p.name, t.name)
          val pc = keyed[ColumnDef](p.columns, t.columns, _.id, _.name)
          val tc = t.columns.map(c => key(c.id, c.name) -> c).toMap
          val colRename = (for (ck, c) <- tc; o <- pc.get(ck) if o.name != c.name yield o.name -> c.name).toMap
          def col(n: String): String = colRename.getOrElse(n, n)
          for c <- t.columns do
            pc.get(key(c.id, c.name)) match
              case None => adds += Op.AddColumn(t.name, c)
              case Some(o) =>
                if o.name != c.name then renames += Op.RenameColumn(t.name, o.name, c.name)
                if o.sqlType != c.sqlType then
                  if widening(o.sqlType, c.sqlType) then types += Op.ChangeType(t.name, c.name, o.sqlType, c.sqlType)
                  else refusals += Refusal(s"${t.name}.${c.name}", s"the type changes from ${o.sqlType} to ${c.sqlType}; only integer to bigint is made (14.6)")
                if o.nullable && !c.nullable then nulls += Op.SetNotNull(t.name, c.name)
                if !o.nullable && c.nullable then nulls += Op.DropNotNull(t.name, c.name)
                if o.default != c.default then defaults += Op.SetDefault(t.name, c.name, c.default)
          for (ck, o) <- pc if !tc.contains(ck) do dropsC += Op.DropColumn(t.name, o.name)

          // constraints and indexes by definition, in the target's names
          def renamedExpr(expr: Option[String]): Option[String] =
            expr.map(s => colRename.foldLeft(s) { case (acc, (oldName, newName)) =>
              acc.replace(com.anjunar.scalaee.orm.core.Mapping.quote(oldName), com.anjunar.scalaee.orm.core.Mapping.quote(newName))
            })
          def norm(k: ConstraintDef) = (k.kind, k.columns.map(col), k.references.map(renamedTable), k.cascade, k.deferrable, k.values, renamedExpr(k.expression))
          val pk = p.constraints
          for k <- t.constraints do
            pk.find(x => norm(x) == (k.kind, k.columns, k.references, k.cascade, k.deferrable, k.values, k.expression)) match
              case Some(x) => if x.name != k.name then renames += Op.RenameConstraint(t.name, x.name, k.name)
              case None    => if k.kind == ConstraintKind.ForeignKey then addFk += Op.AddConstraint(t.name, k) else addK += Op.AddConstraint(t.name, k)
          for x <- pk if !t.constraints.exists(k => norm(x) == (k.kind, k.columns, k.references, k.cascade, k.deferrable, k.values, k.expression)) do
            if x.kind == ConstraintKind.PrimaryKey then
              // the same columns in another order (a Hibernate join table's key, WP18): dropped and added anew
              val same = t.constraints.exists(k => k.kind == ConstraintKind.PrimaryKey && k.columns.sorted == x.columns.map(col).sorted)
              if same then dropsK += Op.DropConstraint(t.name, x.name)
              else refusals += Refusal(s"${t.name}.${x.name}", "the primary key changes (14.6)")
            else if x.kind == ConstraintKind.ForeignKey then dropsFk += Op.DropConstraint(t.name, x.name)
            else dropsK += Op.DropConstraint(t.name, x.name)
          for i <- t.indexes do
            p.indexes.find(x => x.columns.map(col) == i.columns) match
              case Some(x) => if x.name != i.name then renames += Op.RenameIndex(t.name, x.name, i.name)
              case None    => idx += Op.CreateIndex(t.name, i)
          for x <- p.indexes if !t.indexes.exists(i => x.columns.map(col) == i.columns) do dropsK += Op.DropIndex(t.name, x.name)
    for (k, p) <- before.toVector.sortBy(_._2.name) if !after.contains(k) do dropsT += Op.DropTable(p.name)

    // foreign keys first: a key or an index another table's reference stands on goes only after the reference (F-W18-5)
    ops ++= dropsFk.result() ++= dropsK.result() ++= renames.result() ++= creates.result() ++= adds.result() ++= types.result() ++=
      nulls.result() ++= defaults.result() ++= addK.result() ++= addFk.result() ++= idx.result() ++= dropsC.result() ++=
      dropsT.result()
    Plan(ops.result(), refusals.result())
