package com.anjunar.scalaee.orm.core

import com.anjunar.scalaee.orm.core.Mapping.quote

/** The statement texts of a root's aggregate (5.1, 5.2, 5.4, 4.4): fixed per root type, built once. Every statement
  * answers one text column per row; parameters are text, cast in the statement (`$1::jsonb`, `$1::uuid[]`).
  *
  * The aggregate is a tree of owned collections ([[EntityMapping.tree]], depth first). The write statements take the
  * roots as `$1`, then per collection of the tree its part of the diff; every child row names its owner (`__owner`),
  * and a child statement accepts only owners inside the guarded aggregates, so a forged owner or child id changes the
  * counts and the assertion undoes the statement (5.4).
  */
final class Statements(val root: EntityMapping):
  require(root.isRoot)

  /** Every owned collection of the aggregate, depth first: the order of the write statements' parameters. */
  val tree: Vector[CollectionMapping] = root.tree
  private def index(c: CollectionMapping): Int = tree.indexWhere(_ eq c)

  /** The JSON row of an entity: its columns, then each owned to-one entity's row or NULL (4.2: read with its owner). */
  private def row(alias: String, m: EntityMapping): String =
    val cols  = m.columns.map(c => s"$alias.${c.quoted}")
    val eager = m.eager.zipWithIndex.map { (c, k) =>
      val a = s"${alias}_$k"
      val e = c.element
      s"(select ${row(a, e)} from ${e.quotedTable} $a where $a.${quote(c.ownerColumn)} = $alias.${m.id.quoted})"
    }
    (cols ++ eager).mkString("json_build_array(", ", ", ")")

  private def recordset(extra: Seq[String], columns: Seq[ColumnMapping]): String =
    (extra ++ columns.map(c => s"${c.quoted} ${c.codec.sqlType}")).mkString("(", ", ", ")")

  /** The JSON row of a root at alias `r`, as `loadRoots` answers it (for queries, 7.3). */
  val rootRow: String = row("r", root)

  /** The JSON row of a root at another alias (a joined source, 7.1). */
  def rootRowAt(alias: String): String = if alias == "r" then rootRow else row(alias, root)

  /** The roots with their columns and owned to-one entities, for `$1::uuid[]` (4.2: collections stay unloaded). */
  val loadRoots: String =
    s"select ${row("r", root)}::text from ${root.quotedTable} r where r.${root.id.quoted} = any($$1::uuid[])"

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
    val order      = if c.ordered then "c.\"position\"" else s"c.${e.id.quoted}"
    c.path -> s"""select json_build_array(o0.${c.owner.id.quoted}, $ra.${root.version.get.quoted},
       |  coalesce((select json_agg(${row("c", e)} order by $order) from ${e.quotedTable} c
       |            where c.${quote(c.ownerColumn)} = o0.${c.owner.id.quoted}), '[]'::json))::text
       |from $from where o0.${c.owner.id.quoted} = any($$1::uuid[])""".stripMargin
  }.toMap

  /** One load step (4.2): a collection for a chunk of owners (roots or owned entities), with each owner's current root
    * version. One row per owner still in the database: `[owner id, root version, [element rows in order]]`.
    */
  def loadCollection(c: CollectionMapping): String =
    loads.getOrElse(c.path, throw new IllegalArgumentException(s"${c.path} is not a loadable collection of ${root.descriptor.name}"))

  private def returning(alias: String): String =
    (Seq(s"$alias.${root.id.quoted}", s"$alias.${root.version.get.quoted}") ++ root.generated.map(c => s"$alias.${c.quoted}"))
      .mkString(", ")

  /** The answer of a write: one `[id, version, generated columns…]` per written root. */
  private def answer(cte: String): String =
    val row = (Seq(s"g.${root.id.quoted}", s"g.${root.version.get.quoted}") ++ root.generated.map(c => s"g.${c.quoted}"))
      .mkString("json_build_array(", ", ", ")")
    s"(select json_agg($row) from $cte g)"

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
    val into = (ec.map(_.quoted) ++ Seq(own) ++ pos).mkString(", ")
    val sel  = (ec.map(x => s"x.${x.quoted}") ++ Seq("x.\"__owner\"") ++ pos.map("x." + _)).mkString(", ")
    val rs   = recordset(pos.map(_ + " int4") :+ "\"__owner\" uuid", ec)
    s""", i_${index(c)} as (
       |  insert into ${e.quotedTable} ($into)
       |  select $sel
       |  from jsonb_to_recordset($$$param::jsonb) as x$rs
       |  where x."__owner" in (${allOwners(c, insert)})
       |  returning ${e.id.quoted}
       |)""".stripMargin

  /** A new aggregate (5.2): the root and every element at every level, in one statement; foreign keys are checked at
    * its end. Parameters: the roots, then the new elements of each collection of the tree.
    */
  val insert: String =
    val r    = root
    val cols = Seq(r.id, r.version.get) ++ r.written
    val b    = new StringBuilder
    b.append(s"with i_root as (\n  insert into ${r.quotedTable} (${cols.map(_.quoted).mkString(", ")})\n")
    b.append(s"  select x.${r.id.quoted}, 0${r.written.map(c => s", x.${c.quoted}").mkString}\n")
    b.append(s"  from jsonb_to_recordset($$1::jsonb) as x${recordset(Nil, Seq(r.id) ++ r.written)}\n")
    b.append(s"  returning ${returning(r.quotedTable)}\n)")
    for (c, i) <- tree.zipWithIndex do b.append(insertPart(c, 2 + i, insert = true))
    val counts = tree.indices.map(i => s"(select count(*) from i_$i) = jsonb_array_length($$${2 + i}::jsonb)")
    b.append(s"\nselect error_on_null(case when ${(Seq("true") ++ counts).mkString(" and ")} then ${answer("i_root")} end)::text")
    b.toString

  /** A save of aggregates that exist (5.2 with the masks of 5.3 and the assertion of 5.4). The answer is NULL when the
    * guard found no row (stale). Parameters: the roots, then per collection of the tree the deleted, the updated and
    * the inserted elements; `error_on_null` raises SQLSTATE 22004 and undoes everything when a root of `$1` was not
    * guarded or a child statement touched another number of rows than the diff named.
    */
  val update: String =
    val r = root
    val b = new StringBuilder
    b.append(s"with guard as (\n  update ${r.quotedTable} o set ${r.version.get.quoted} = o.${r.version.get.quoted} + 1")
    for c <- r.written do b.append(s",\n    ${c.quoted} = case when x.m ? '${c.column}' then x.${c.quoted} else o.${c.quoted} end")
    b.append(s"\n  from jsonb_to_recordset($$1::jsonb) as x${recordset(Seq("\"expected\" int8", "m jsonb"), Seq(r.id) ++ r.written)}\n")
    b.append(s"  where o.${r.id.quoted} = x.${r.id.quoted} and o.${r.version.get.quoted} = x.\"expected\"\n")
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
      val assigns = pos.map(p => s"$p = case when x.m ? 'position' then x.$p else c.$p end") ++
        e.written.map(col => s"${col.quoted} = case when x.m ? '${col.column}' then x.${col.quoted} else c.${col.quoted} end")
      if assigns.isEmpty then
        b.append(s", u_$i as (\n  select 1 from jsonb_array_elements($$$pu::jsonb) where false\n)")
      else
        b.append(s""", u_$i as (
           |  update ${e.quotedTable} c set ${assigns.mkString(",\n    ")}
           |  from jsonb_to_recordset($$$pu::jsonb) as x${recordset(Seq("m jsonb") ++ pos.map(_ + " int4") :+ "\"__owner\" uuid", ec)}
           |  where c.${e.id.quoted} = x.${e.id.quoted} and c.$own = x."__owner" and x."__owner" in (${existingOwners(c)})
           |  returning 1
           |)""".stripMargin)
      b.append(insertPart(c, pi, insert = false))
    val checks = tree.indices.flatMap { i =>
      Seq(s"(select count(*) from d_$i) = jsonb_array_length($$${2 + 3 * i}::jsonb)",
          s"(select count(*) from u_$i) = jsonb_array_length($$${3 + 3 * i}::jsonb)",
          s"(select count(*) from i_$i) = jsonb_array_length($$${4 + 3 * i}::jsonb)")
    }
    b.append(s"\nselect case when not exists (select 1 from guard) then null\n")
    // Every root guarded (saveAll: all or nothing, 5.4), every child statement as many rows as its array.
    val all = s"(select count(*) from guard) = jsonb_array_length($$1::jsonb)" +: checks
    b.append(s"  else error_on_null(case when ${all.mkString("\n    and ")}\n")
    b.append(s"    then ${answer("guard")} end)::text end")
    b.toString

  /** A delete (4.4): the version guard; the elements at every level go by `ON DELETE CASCADE`. No row: stale or gone. */
  val delete: String =
    s"delete from ${root.quotedTable} where ${root.id.quoted} = $$1::uuid and ${root.version.get.quoted} = $$2::int8 returning ${root.id.quoted}::text"

  /** The lock of a locking load (4.5): on the root row, before the load. */
  val lock: String =
    s"select ${root.id.quoted}::text from ${root.quotedTable} where ${root.id.quoted} = $$1::uuid for no key update"

  /** The tables of the aggregate, root first (for dropping in reverse). */
  def tables: Seq[String] = root.quotedTable +: tree.map(_.element.quotedTable)

  /** The DDL for the laboratory (phase 3 derives it properly, with stable ids). */
  def ddl: Seq[String] =
    def colDef(c: ColumnMapping): String =
      val tpe = c.codec.sqlType
      val nn  = if c.codec.nullable then "" else " not null"
      val ref = c.codec match
        case r: Codec.Reference => s" references ${root.mapping.of(r.target).quotedTable}"
        case _                  => ""
      val default = if c.generated then (if tpe == "timestamptz" then " default now()" else "") else ""
      s"${c.quoted} $tpe$nn$ref$default"
    val r = root
    val rootDdl =
      s"create table ${r.quotedTable} (${r.id.quoted} uuid primary key, ${r.version.get.quoted} int8 not null${r.data.map(c => ", " + colDef(c)).mkString})"
    val elements = tree.flatMap { c =>
      val e   = c.element
      val own = quote(c.ownerColumn)
      val pos = if c.ordered then ", \"position\" int4 not null" else ""
      val key = c.holding match
        case Holding.List => s", unique ($own, \"position\") deferrable initially immediate"
        case Holding.One  => s", unique ($own) deferrable initially immediate"
        case Holding.Set  => ""
      val table =
        s"create table ${e.quotedTable} (${e.id.quoted} uuid primary key, $own uuid not null references ${c.owner.quotedTable} on delete cascade" +
          s"$pos${e.data.map(x => ", " + colDef(x)).mkString}$key)"
      if c.holding == Holding.Set then Seq(table, s"create index on ${e.quotedTable} ($own)") else Seq(table)
    }
    rootDdl +: elements
