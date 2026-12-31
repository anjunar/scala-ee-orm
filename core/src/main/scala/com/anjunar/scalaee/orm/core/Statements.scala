package com.anjunar.scalaee.orm.core

import com.anjunar.scalaee.orm.core.Mapping.quote

/** PostgreSQL's statement texts of a root's aggregate (5.1, 5.2, 5.4, 4.4; the dialect seam, 14.4): fixed per root type, built once. Every statement
  * answers one text column per row; parameters are text, cast in the statement (`$1::jsonb`, `$1::uuid[]`).
  *
  * The aggregate is a tree of owned collections ([[EntityMapping.tree]], depth first). The write statements take the
  * roots as `$1`, then per collection of the tree its part of the diff; every child row names its owner (`__owner`),
  * and a child statement accepts only owners inside the guarded aggregates, so a forged owner or child id changes the
  * counts and the assertion undoes the statement (5.4).
  */
private[orm] final class PostgresStatements(val root: EntityMapping, locales: Seq[String] = Nil) extends AggregateStatements:
  require(root.isRoot && !root.isVariant)
  import Statements.Locale

  /** The columns of the aggregate's scope and what an insert writes there: its tenant (8.1), its space (8.1.1). */
  private val scope: Seq[(String, String)] = Statements.scopeColumns(root)
  private val scopeCols   = scope.map(_._1)
  private val scopeValues = scope.map(_._2)
  private def scoped(alias: String): String = Statements.inScope(root, alias).map(" and " + _).mkString

  /** A column's value in a row: a localized one in the session's locale, falling back through the database's (8.2). */
  private def value(alias: String, c: ColumnMapping): String =
    if c.localized then Statements.localizedRead(s"$alias.${c.quoted}", Statements.languages(c, locales), !c.codec.nullable)
    else s"$alias.${c.quoted}"

  /** A column's new value from a recordset `x`, for an insert. A localized column's field is `jsonb`: a string is the
    * session's locale's value, an object every locale's (the editor, WP2). */
  private def inserted(c: ColumnMapping): String =
    if c.localized then
      s"case when x.${c.quoted} is null then null when jsonb_typeof(x.${c.quoted}) = 'object' then x.${c.quoted} else jsonb_build_object($Locale, x.${c.quoted}) end"
    else s"x.${c.quoted}"

  /** A column's new value from a recordset `x` over the row `o`, for an update: a localized one changes its locale only,
    * or is replaced by every locale's values where the editor wrote it (WP2; the version guard protects the rest). */
  private def updated(o: String, c: ColumnMapping): String =
    if c.localized then
      s"case when jsonb_typeof(x.${c.quoted}) = 'object' then x.${c.quoted} when x.${c.quoted} is null then coalesce($o.${c.quoted}, '{}'::jsonb) - $Locale else coalesce($o.${c.quoted}, '{}'::jsonb) || jsonb_build_object($Locale, x.${c.quoted}) end"
    else s"x.${c.quoted}"

  /** The discriminator column of a hierarchy, as a recordset column (3.5). */
  private def disc(m: EntityMapping): Seq[String] = m.discriminatorColumn.toSeq.map(d => s"${quote(d)} text")

  /** Every owned collection of the aggregate, depth first: the order of the write statements' parameters. */
  val tree: Vector[CollectionMapping] = root.tree
  private def index(c: CollectionMapping): Int = tree.indexWhere(_ eq c)

  /** The JSON row of an entity: its columns, then each owned to-one entity's row or NULL (4.2: read with its owner). */
  private def row(alias: String, m: EntityMapping, last: String = ""): String =
    val cols  = m.columns.map(c => if Codec.deferredOf(c.codec).isDefined then Statements.deferredRead(alias, m, c) else value(alias, c)) ++
      m.discriminatorColumn.map(d => s"$alias.${quote(d)}")
    val eager = m.eager.zipWithIndex.map { (c, k) =>
      val a = s"${alias}_$k"
      val e = c.element
      s"(select ${row(a, e)} from ${e.quotedTable} $a where $a.${quote(c.ownerColumn)} = $alias.${m.id.quoted})"
    }
    (cols ++ eager).mkString("json_build_array(", ", ", s"$last)")

  /** A root's row: with its space at the end where the session reads every one (8.1.1). */
  private def rootRowOf(alias: String): String = row(alias, root, if root.spaceScoped then Statements.rowSpace(alias) else "")

  private def recordset(extra: Seq[String], columns: Seq[ColumnMapping]): String =
    (extra ++ columns.map(c => s"${c.quoted} ${if c.localized then "jsonb" else c.codec.sqlType}")).mkString("(", ", ", ")")

  /** The JSON row of a root at alias `r`, as `loadRoots` answers it (for queries, 7.3). */
  val rootRow: String = rootRowOf("r")

  /** The JSON row of a root at another alias (a joined source, 7.1). */
  def rootRowAt(alias: String): String = if alias == "r" then rootRow else rootRowOf(alias)

  /** The roots with their columns and owned to-one entities, for `$1::uuid[]` (4.2: collections stay unloaded). */
  val loadRoots: String =
    s"select $rootRow::text from ${root.quotedTable} r where r.${root.id.quoted} = any($$1::uuid[])${scoped("r")}"

  /** The owner's table joined up to the root (alias `o0` the owner, the last alias the root). */
  private def chain(owner: EntityMapping): (String, String) =
    var m     = owner
    var alias = "o0"
    val from  = new StringBuilder(s"${m.quotedTable} o0")
    var k     = 0
    while m.parent.isDefined do
      val p    = m.parent.get
      val next = s"o${k + 1}"
      from.append(s" join ${p.owner.quotedTable} $next on $alias.${quote(p.ownerColumn)} = $next.${p.owner.id.quoted}")
      m = p.owner
      alias = next
      k += 1
    (from.toString, alias)

  private val loads: Map[String, String] = tree.filterNot(_.eager).map { c =>
    val e          = c.element
    val (from, ra) = chain(c.owner)
    val order      = if c.ordered then "c.\"position\"" else (c.order.map((col, asc) => s"c.${col.quoted} ${if asc then "asc" else "desc"}") :+ s"c.${e.id.quoted}").mkString(", ")
    c.path -> s"""select json_build_array(o0.${c.owner.id.quoted}, $ra.${root.version.get.quoted},
       |  case when c.${e.id.quoted} is null then null else ${row("c", e)} end)::text
       |from $from left join ${e.quotedTable} c on c.${quote(c.ownerColumn)} = o0.${c.owner.id.quoted}
       |where o0.${c.owner.id.quoted} = any($$1::uuid[])${scoped(ra)} order by o0.${c.owner.id.quoted}, $order""".stripMargin
  }.toMap

  /** One load step (4.2): a collection for a chunk of owners (roots or owned entities), with each owner's current root
    * version. One row per element, `[owner id, root version, element row]`, grouped by owner and in the collection's
    * order; an owner without elements has one row whose element is null; an owner no longer in the database has none.
    * Flat rows, not one `json_agg` per owner: the server builds them in half the time (G3-F1, E-O23).
    */
  def loadCollection(c: CollectionMapping): String =
    loads.getOrElse(c.path, throw new IllegalArgumentException(s"${c.path} is not a loadable collection of ${root.descriptor.name}"))

  /** Every many-to-many member of the aggregate (WP11), in the order of the write statements' link parameters. */
  override val links: Vector[LinkMapping] = root.linkTree

  /** `@OrderBy` on a set of references (1.1, WP19): the target's row joined for its columns. */
  private def sorted(l: LinkMapping): String =
    if l.order.isEmpty then "" else s" left join ${l.target.quotedTable} lt on lt.${l.target.id.quoted} = k.${quote(l.targetColumn)}"
  private def linkOrder(l: LinkMapping): String =
    l.order.map((col, asc) => s"lt.${col.quoted} ${if asc then "asc" else "desc"}, ").mkString
  private val linkLoads: Map[String, String] = links.map { l =>
    val o          = l.owner
    val (from, ra) = chain(o)
    l.path -> s"""select json_build_array(o0.${o.id.quoted}, $ra.${root.version.get.quoted}, k.${quote(l.targetColumn)})::text
       |from $from left join ${l.quotedTable} k on k.${quote(l.ownerColumn)} = o0.${o.id.quoted}${sorted(l)}
       |where o0.${o.id.quoted} = any($$1::uuid[])${scoped(ra)} order by o0.${o.id.quoted}, ${linkOrder(l)}k.${quote(l.positionColumn.getOrElse(l.targetColumn))}""".stripMargin
  }.toMap


  override def loadLinks(l: LinkMapping): String =
    linkLoads.getOrElse(l.path, throw new IllegalArgumentException(s"${l.path} is not a many-to-many member of ${root.descriptor.name}"))

  /** The ids of `o`'s rows that existed before the statement, inside the guarded aggregates. */
  private def existingIds(o: EntityMapping): String = o.parent match
    case None    => s"select g.${root.id.quoted} from guard g"
    case Some(p) => s"select e.${o.id.quoted} from ${o.quotedTable} e where e.${quote(p.ownerColumn)} in (${existingOwners(p)})"

  /** The ids of `o`'s rows this statement inserts. */
  private def freshIds(o: EntityMapping, insert: Boolean): Option[String] = o.parent match
    case None    => if insert then Some(s"select g.${root.id.quoted} from i_root g") else None
    case Some(p) => Some(s"select n.${o.id.quoted} from i_${index(p)} n")

  /** The added links of member `j` (WP11): owners among the guarded aggregates' rows, old or new. */
  private def linkInsert(j: Int, param: Int, insert: Boolean): String =
    val l      = links(j)
    val owners = ((if insert then None else Some(existingIds(l.owner))) ++ freshIds(l.owner, insert)).mkString(" union all ")
    val pos    = l.positionColumn.toSeq
    val into   = (Seq(quote(l.ownerColumn), quote(l.targetColumn)) ++ pos.map(quote) ++ scopeCols).mkString(", ")
    val sel    = (Seq("x.\"o\"", "x.\"t\"") ++ pos.map(_ => "x.\"p\"") ++ scopeValues).mkString(", ")
    s""", li_$j as (
       |  insert into ${l.quotedTable} ($into)
       |  select $sel from jsonb_to_recordset($$$param::jsonb) as x("o" uuid, "t" uuid, "p" int4)
       |  where x."o" in ($owners)
       |  returning 1
       |)""".stripMargin

  /** The removed links of member `j` (WP11): only of rows that existed; a list's by position (WP11b). */
  private def linkDelete(j: Int, param: Int): String =
    val l   = links(j)
    val key = l.positionColumn.fold(s"k.${quote(l.targetColumn)} = d.\"t\"")(p => s"k.${quote(p)} = d.\"p\"")
    s""", ld_$j as (
       |  delete from ${l.quotedTable} k using jsonb_to_recordset($$$param::jsonb) as d("o" uuid, "t" uuid, "p" int4)
       |  where k.${quote(l.ownerColumn)} = d."o" and $key and d."o" in (${existingIds(l.owner)})
       |  returning 1
       |)""".stripMargin

  /** The positions of a list of references whose target changed (WP11b): a move or a replacement is an update of the
    * target at a position, so the key `(owner, position)` is never taken twice within the statement.
    */
  private def linkUpdate(j: Int, param: Int): String =
    val l = links(j)
    val p = quote(l.positionColumn.get)
    s""", lu_$j as (
       |  update ${l.quotedTable} k set ${quote(l.targetColumn)} = x."t" from jsonb_to_recordset($$$param::jsonb) as x("o" uuid, "t" uuid, "p" int4)
       |  where k.${quote(l.ownerColumn)} = x."o" and k.$p = x."p" and x."o" in (${existingIds(l.owner)})
       |  returning 1
       |)""".stripMargin

  private def returning(alias: String): String =
    (Seq(s"$alias.${root.id.quoted}", s"$alias.${root.version.get.quoted}") ++ root.generated.map(c => s"$alias.${c.quoted}"))
      .mkString(", ")

  /** The answer of a write: one `[id, version, generated columns…]` per written root, then one `[id, generated
    * columns…]` per inserted element with `@Generated` members (1.1, WP3, P1-F4), in the same statement.
    */
  private def answer(cte: String): String =
    val row = (Seq(s"g.${root.id.quoted}", s"g.${root.version.get.quoted}") ++ root.generated.map(c => s"g.${c.quoted}"))
      .mkString("json_build_array(", ", ", ")")
    val elements = tree.zipWithIndex.filter(_._1.element.generated.nonEmpty).map { (c, i) =>
      val e = c.element
      s"select json_build_array(${(e.id +: e.generated).map(x => s"g.${x.quoted}").mkString(", ")}) from i_$i g"
    }
    if elements.isEmpty then s"(select json_agg($row) from $cte g)"
    else s"(select json_agg(s.a) from (select $row as a from $cte g union all ${elements.mkString(" union all ")}) s)"

  /** The assertion (5.4): `value` where every condition of `holds` does, else SQLSTATE 22004, which undoes the whole
    * statement. `jsonb_set_lax` raises it for a null value in every version since 13, `error_on_null` (19) in the newest
    * only. The count of `cte` stands in its path so that the planner cannot evaluate the call: with constants alone it
    * would raise while the statement is planned, whatever the `case` says.
    */
  private def asserted(holds: Seq[String], value: String, cte: String): String =
    s"""case when ${holds.mkString("\n    and ")}
       |    then $value::text
       |    else jsonb_set_lax('{}', array[(select count(*) from $cte)::text], null, true, 'raise_exception')::text end""".stripMargin

  /** The owners of `c`'s rows that existed before the statement, inside the guarded aggregates. */
  private def existingOwners(c: CollectionMapping): String = c.owner.parent match
    case None => s"select g.${root.id.quoted} from guard g"
    case Some(p) =>
      val o = c.owner
      s"select o.${o.id.quoted} from ${o.quotedTable} o where o.${quote(p.ownerColumn)} in (${existingOwners(p)})"

  /** Every owner a new row of `c` may name: the existing ones (update) and those this statement inserts. */
  private def allOwners(c: CollectionMapping, insert: Boolean): String = c.owner.parent match
    case None => if insert then s"select g.${root.id.quoted} from i_root g" else s"select g.${root.id.quoted} from guard g"
    case Some(p) =>
      val fresh = s"select n.${c.owner.id.quoted} from i_${index(p)} n"
      if insert then fresh else s"${existingOwners(c)} union all $fresh"

  private def insertPart(c: CollectionMapping, param: Int, insert: Boolean): String =
    val e    = c.element
    val ec   = Seq(e.id) ++ e.written
    val own  = quote(c.ownerColumn)
    val pos  = if c.ordered then Seq("\"position\"") else Nil
    val dc   = e.discriminatorColumn.map(quote).toSeq
    val into = (ec.map(_.quoted) ++ Seq(own) ++ pos ++ dc ++ scopeCols).mkString(", ")
    val sel  = (ec.map(inserted) ++ Seq("x.\"__owner\"") ++ pos.map("x." + _) ++ dc.map("x." + _) ++
      scopeValues).mkString(", ")
    val rs   = recordset(pos.map(_ + " int4") ++ disc(e) :+ "\"__owner\" uuid", ec)
    s""", i_${index(c)} as (
       |  insert into ${e.quotedTable} ($into)
       |  select $sel
       |  from jsonb_to_recordset($$$param::jsonb) as x$rs
       |  where x."__owner" in (${allOwners(c, insert)})
       |  returning ${(e.id +: e.generated).map(_.quoted).mkString(", ")}
       |)""".stripMargin

  /** A new aggregate (5.2): the root and every element at every level, in one statement; foreign keys are checked at
    * its end. Parameters: the roots, then the new elements of each collection of the tree. A tenant-scoped aggregate's
    * rows get the session's tenant (8.1), a space-scoped one's its space (8.1.1); a hierarchy's rows their
    * discriminator (3.5).
    */
  val insert: String =
    val r    = root
    val dc   = r.discriminatorColumn.map(quote).toSeq
    val cols = Seq(r.id.quoted, r.version.get.quoted) ++ dc ++ scopeCols ++ r.written.map(_.quoted)
    val vals = Seq(s"x.${r.id.quoted}", "0") ++ dc.map("x." + _) ++ scopeValues ++ r.written.map(inserted)
    val b    = new StringBuilder
    b.append(s"with i_root as (\n  insert into ${r.quotedTable} (${cols.mkString(", ")})\n")
    b.append(s"  select ${vals.mkString(", ")}\n")
    b.append(s"  from jsonb_to_recordset($$1::jsonb) as x${recordset(disc(r), Seq(r.id) ++ r.written)}\n")
    b.append(s"  returning ${returning(r.quotedTable)}\n)")
    for (c, i) <- tree.zipWithIndex do b.append(insertPart(c, 2 + i, insert = true))
    val counts = tree.indices.map(i => s"(select count(*) from i_$i) = jsonb_array_length($$${2 + i}::jsonb)")
    val lp = 2 + tree.size
    for j <- links.indices do b.append(linkInsert(j, lp + j, insert = true))
    val linkCounts = links.indices.map(j => s"(select count(*) from li_$j) = jsonb_array_length($$${lp + j}::jsonb)")
    b.append(s"\nselect ${asserted(("exists (select 1 from i_root)" +: counts) ++ linkCounts, answer("i_root"), "i_root")}")
    b.toString

  /** A save of aggregates that exist (5.2 with the masks of 5.3 and the assertion of 5.4). The answer is NULL when the
    * guard found no row (stale). Parameters: the roots, then per collection of the tree the deleted, the updated and
    * the inserted elements; the assertion raises SQLSTATE 22004 and undoes everything when a root of `$1` was not
    * guarded or a child statement touched another number of rows than the diff named. The guard is also the tenant's
    * (8.1) and the space's (8.1.1): the owned rows are reached through it.
    */
  val update: String =
    val r = root
    val b = new StringBuilder
    b.append(s"with guard as (\n  update ${r.quotedTable} o set ${r.version.get.quoted} = o.${r.version.get.quoted} + 1")
    for c <- r.written do b.append(s",\n    ${c.quoted} = case when x.m ? '${c.column}' then ${updated("o", c)} else o.${c.quoted} end")
    b.append(s"\n  from jsonb_to_recordset($$1::jsonb) as x${recordset(Seq("\"expected\" int8", "m jsonb"), Seq(r.id) ++ r.written)}\n")
    b.append(s"  where o.${r.id.quoted} = x.${r.id.quoted} and o.${r.version.get.quoted} = x.\"expected\"${scoped("o")}\n")
    b.append(s"  returning ${returning("o")}\n)")
    for (c, i) <- tree.zipWithIndex do
      val e   = c.element
      val ec  = Seq(e.id) ++ e.written
      val own = quote(c.ownerColumn)
      val (pd, pu, pi) = (2 + 3 * i, 3 + 3 * i, 4 + 3 * i)
      b.append(s""", d_$i as (
         |  delete from ${e.quotedTable} c using jsonb_to_recordset($$$pd::jsonb) as d(${e.id.quoted} uuid, "__owner" uuid)
         |  where c.${e.id.quoted} = d.${e.id.quoted} and c.$own = d."__owner" and d."__owner" in (${existingOwners(c)})
         |  returning 1
         |)""".stripMargin)
      val pos     = if c.ordered then Seq("\"position\"") else Nil
      // a move within the aggregate (1.1, WP6): `__from` names the row's present owner, `__owner` the new one
      val assigns = Seq(s"$own = x.\"__owner\"") ++ pos.map(p => s"$p = case when x.m ? 'position' then x.$p else c.$p end") ++
        e.written.map(col => s"${col.quoted} = case when x.m ? '${col.column}' then ${updated("c", col)} else c.${col.quoted} end")
      b.append(s""", u_$i as (
         |  update ${e.quotedTable} c set ${assigns.mkString(",\n    ")}
         |  from jsonb_to_recordset($$$pu::jsonb) as x${recordset(Seq("m jsonb") ++ pos.map(_ + " int4") ++ Seq("\"__owner\" uuid", "\"__from\" uuid"), ec)}
         |  where c.${e.id.quoted} = x.${e.id.quoted} and c.$own = coalesce(x."__from", x."__owner")
         |    and coalesce(x."__from", x."__owner") in (${existingOwners(c)}) and x."__owner" in (${allOwners(c, insert = false)})
         |  returning 1
         |)""".stripMargin)

      b.append(insertPart(c, pi, insert = false))
    // per link: the deleted, the updated (a list's, WP11b; a set has none) and the inserted rows
    val lp = 2 + 3 * tree.size
    for j <- links.indices do
      b.append(linkDelete(j, lp + 3 * j))
      if links(j).ordered then b.append(linkUpdate(j, lp + 3 * j + 1))
      b.append(linkInsert(j, lp + 3 * j + 2, insert = false))
    val checks = tree.indices.flatMap { i =>
      Seq(s"(select count(*) from d_$i) = jsonb_array_length($$${2 + 3 * i}::jsonb)",
          s"(select count(*) from u_$i) = jsonb_array_length($$${3 + 3 * i}::jsonb)",
          s"(select count(*) from i_$i) = jsonb_array_length($$${4 + 3 * i}::jsonb)")
    }
    val linkChecks = links.indices.flatMap { j =>
      val upd = if links(j).ordered then s"(select count(*) from lu_$j)" else "0"
      Seq(s"(select count(*) from ld_$j) = jsonb_array_length($$${lp + 3 * j}::jsonb)",
          s"$upd = jsonb_array_length($$${lp + 3 * j + 1}::jsonb)",
          s"(select count(*) from li_$j) = jsonb_array_length($$${lp + 3 * j + 2}::jsonb)")
    }
    b.append(s"\nselect case when not exists (select 1 from guard) then null\n")
    // Every root guarded (saveAll: all or nothing, 5.4), every child statement as many rows as its array.
    val all = (s"(select count(*) from guard) = jsonb_array_length($$1::jsonb)" +: checks) ++ linkChecks
    b.append(s"  else ${asserted(all, answer("guard"), "guard")} end")
    b.toString

  /** A delete (4.4): the version guard; the elements at every level go by `ON DELETE CASCADE`. No row: stale or gone. */
  val delete: String =
    s"delete from ${root.quotedTable} r where r.${root.id.quoted} = $$1::uuid and r.${root.version.get.quoted} = $$2::int8${scoped("r")} returning r.${root.id.quoted}::text"

  override val forceIncrement: String =
    val v = root.version.get.quoted
    s"update ${root.quotedTable} r set $v = r.$v + 1 where r.${root.id.quoted} = $$1::uuid and r.$v = $$2::int8${scoped("r")} returning r.$v::text"

  /** The lock of a locking load (4.5): on the root row, before the load; answers the row's version (1.1, WP15), which a
    * root the session holds must have. A wait clause may follow (`Dialect.lockWait`).
    */
  val lock: String =
    s"select r.${root.version.get.quoted}::text from ${root.quotedTable} r where r.${root.id.quoted} = $$1::uuid${scoped("r")} for no key update"

object Statements:
  /** A deferred column in a loaded row (WP12b): the row's id in its place, NULL where the column is; never its value.
    * Both databases test a value's NULL without reading it.
    */
  def deferredRead(alias: String, m: EntityMapping, c: ColumnMapping): String =
    if c.codec.nullable then s"case when $alias.${c.quoted} is null then null else $alias.${m.id.quoted} end"
    else s"$alias.${m.id.quoted}"
  /** Stands for the session's tenant in a statement's text (8.1); the session binds it as a parameter after the others. */
  final val Tenant = "__ORM_TENANT__"
  /** Stands for the session's locale (8.2), bound after the tenant. */
  final val Locale = "__ORM_LOCALE__"
  /** The tenant column of a tenant-scoped table (8.1). */
  final val TenantColumn = "tenant"
  /** Stands for the session's space (2.1, 8.1.1), bound after the tenant and the locale. */
  final val Space = "__ORM_SPACE__"
  /** The space column of a space-scoped table (8.1.1), a `uuid`. */
  final val SpaceColumn = "space"

  /** Stands for the condition that the row `alias` is of the session's space (8.1.1): `alias."space" = <the space>`, or
    * nothing to meet where the session reads every space of its tenant. So a statement's text is one for both, and
    * only this condition ever goes; the tenant's stays.
    */
  def inSpace(alias: String): String = s"$inSpaceMark$alias]__"
  private[orm] final val inSpaceMark = "__ORM_IN_SPACE["
  private val InSpace = """__ORM_IN_SPACE\[(.*?)\]__""".r

  /** Stands for the last value of a root's row (8.1.1): its space, where the session reads every one; else nothing. */
  def rowSpace(alias: String): String = s"$rowSpaceMark$alias]__"
  private final val rowSpaceMark = "__ORM_ROW_SPACE["
  private val RowSpace = """__ORM_ROW_SPACE\[(.*?)\]__""".r

  /** The conditions that a row of `m`'s table at `alias` is of the session's tenant (8.1) and space (8.1.1). */
  def inScope(m: EntityMapping, alias: String): Seq[String] =
    (if m.tenantScoped then Seq(s"$alias.${quote(TenantColumn)} = $Tenant") else Nil) ++
      (if m.spaceScoped then Seq(inSpace(alias)) else Nil)

  /** The columns every table of `m`'s aggregate has for its tenant and its space, with what an insert writes there. */
  def scopeColumns(m: EntityMapping): Seq[(String, String)] =
    (if m.tenantScoped then Seq(quote(TenantColumn) -> Tenant) else Nil) ++
      (if m.spaceScoped then Seq(quote(SpaceColumn) -> Space) else Nil)

  /** `sql` for a session of one space, or for one that reads every space of its tenant (8.1.1). */
  def spaced(sql: String, everySpace: Boolean): String =
    if !sql.contains(inSpaceMark) && !sql.contains(rowSpaceMark) then sql
    else
      val column    = quote(SpaceColumn)
      val condition = InSpace.replaceAllIn(sql, m =>
        java.util.regex.Matcher.quoteReplacement(if everySpace then "true" else s"${m.group(1)}.$column = $Space"))
      RowSpace.replaceAllIn(condition, m =>
        java.util.regex.Matcher.quoteReplacement(if everySpace then s", ${m.group(1)}.$column" else ""))

  /** A localized column read in the session's exact locale, then in `languages` in turn, then in the first language
    * the value has in key order (8.2, D-I3). */
  def localizedRead(column: String, languages: Seq[String]): String = localizedRead(column, languages, required = false)

  /** The same; for a member that is `required` (not optional) the empty text where no language has a value, as a row
    * of `I18nMigration.emptyObjects` holds (`{}`, F-W18-6), so that its codec never meets null.
    */
  def localizedRead(column: String, languages: Seq[String], required: Boolean): String =
    ((s"$column ->> $Locale" +: languages.map(l => s"$column ->> '${l.replace("'", "''")}'")) :+
      s"(select e.value from jsonb_each_text($column) e order by e.key limit 1)")
      .++(if required then Seq("''") else Nil)
      .mkString("coalesce(", ", ", ")")

  /** The languages a localized column is read in after the session's exact locale (D-I3). */
  def languages(c: ColumnMapping, locales: Seq[String]): Seq[String] = (c.localeChain ++ locales).distinct

  /** The text a session sends: the tokens replaced by parameters after the `params` given ones, cast to text; and
    * whether the tenant and the locale are used.
    */
  def bind(sql: String, params: Int): (String, Boolean, Boolean) =
    val t = sql.contains(Tenant)
    val l = sql.contains(Locale)
    var n = params
    var s = sql
    if t then { n += 1; s = s.replace(Tenant, s"$$$n::text") }
    if l then { n += 1; s = s.replace(Locale, s"$$$n::text") }
    (s, t, l)
