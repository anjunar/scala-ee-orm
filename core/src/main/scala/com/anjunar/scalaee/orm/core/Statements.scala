package com.anjunar.scalaee.orm.core

import com.anjunar.scalaee.orm.core.Mapping.quote

/** The statement texts of a root's aggregate (5.1, 5.2, 5.4, 4.4): fixed per root type, built once. Every statement
  * answers one text column per row; parameters are text, cast in the statement (`$1::jsonb`, `$1::uuid[]`).
  */
final class Statements(val root: EntityMapping):
  require(root.isRoot)

  private def row(alias: String, m: EntityMapping): String =
    m.columns.map(c => s"$alias.${c.quoted}").mkString("json_build_array(", ", ", ")")

  private def recordset(m: EntityMapping, extra: Seq[String], columns: Seq[ColumnMapping]): String =
    (extra ++ columns.map(c => s"${c.quoted} ${c.codec.sqlType}")).mkString("(", ", ", ")")

  /** The roots with their columns, for `$1::uuid[]` (4.2: collections stay unloaded). One row per root found. */
  val loadRoots: String =
    s"select ${row("r", root)}::text from ${root.quotedTable} r where r.${root.id.quoted} = any($$1::uuid[])"

  /** One load step (4.2): a collection for a chunk of owners, with each owner's current root version. One row per
    * owner still in the database: `[owner id, root version, [element rows in position order]]`.
    */
  def loadCollection(c: CollectionMapping): String =
    val e = c.element
    s"""select json_build_array(r.${root.id.quoted}, r.${root.version.get.quoted},
       |  coalesce((select json_agg(${row("c", e)} order by c."position") from ${e.quotedTable} c
       |            where c.${quote(c.ownerColumn)} = r.${root.id.quoted}), '[]'::json))::text
       |from ${root.quotedTable} r where r.${root.id.quoted} = any($$1::uuid[])""".stripMargin

  private def returning(alias: String): String =
    (Seq(s"$alias.${root.id.quoted}", s"$alias.${root.version.get.quoted}") ++ root.generated.map(c => s"$alias.${c.quoted}"))
      .mkString(", ")

  private def answer(alias: String): String =
    (Seq(s"$alias.${root.version.get.quoted}") ++ root.generated.map(c => s"$alias.${c.quoted}")).mkString("json_build_array(", ", ", ")")

  /** A new aggregate (5.2): the root and every element, in one statement; foreign keys are checked at its end.
    * Parameters: the root, then the elements of each collection.
    */
  val insert: String =
    val r    = root
    val cols = Seq(r.id, r.version.get) ++ r.written
    val b    = new StringBuilder
    b.append(s"with i_root as (\n  insert into ${r.quotedTable} (${cols.map(_.quoted).mkString(", ")})\n")
    b.append(s"  select x.${r.id.quoted}, 0${r.written.map(c => s", x.${c.quoted}").mkString}\n")
    b.append(s"  from jsonb_to_recordset($$1::jsonb) as x${recordset(r, Nil, Seq(r.id) ++ r.written)}\n")
    b.append(s"  returning ${returning(r.quotedTable)}\n)")
    for (c, i) <- r.collections.zipWithIndex do
      val e  = c.element
      val ec = Seq(e.id) ++ e.written
      val p  = 2 + i
      b.append(s", i_$i as (\n  insert into ${e.quotedTable} (${(ec.map(_.quoted) ++ Seq(quote(c.ownerColumn), "\"position\"")).mkString(", ")})\n")
      b.append(s"  select ${ec.map(x => s"x.${x.quoted}").mkString(", ")}, g.${r.id.quoted}, x.\"position\"\n")
      b.append(s"  from i_root g, jsonb_to_recordset($$$p::jsonb) as x${recordset(e, Seq("\"position\" int4"), ec)}\n")
      b.append("  returning 1\n)")
    val counts = r.collections.indices.map(i => s"(select count(*) from i_$i) = jsonb_array_length($$${2 + i}::jsonb)")
    b.append(s"\nselect error_on_null(case when ${(Seq("true") ++ counts).mkString(" and ")} then (select ${answer("g")} from i_root g) end)::text")
    b.toString

  /** A save of an aggregate that exists (5.2 with the masks of 5.3 and the assertion of 5.4). The answer is NULL when
    * the guard found no row (stale). Parameters: the root, then per collection the deleted ids, the updated and the
    * inserted elements; `error_on_null` raises SQLSTATE 22004 and undoes everything when a child
    * statement touched another number of rows than the diff named.
    */
  val update: String =
    val r = root
    val b = new StringBuilder
    b.append(s"with guard as (\n  update ${r.quotedTable} o set ${r.version.get.quoted} = o.${r.version.get.quoted} + 1")
    for c <- r.written do b.append(s",\n    ${c.quoted} = case when x.m ? '${c.column}' then x.${c.quoted} else o.${c.quoted} end")
    b.append(s"\n  from jsonb_to_recordset($$1::jsonb) as x${recordset(r, Seq("\"expected\" int8", "m jsonb"), Seq(r.id) ++ r.written)}\n")
    b.append(s"  where o.${r.id.quoted} = x.${r.id.quoted} and o.${r.version.get.quoted} = x.\"expected\"\n")
    b.append(s"  returning ${returning("o")}\n)")
    for (c, i) <- r.collections.zipWithIndex do
      val e  = c.element
      val ec = Seq(e.id) ++ e.written
      val (pd, pu, pi) = (2 + 3 * i, 3 + 3 * i, 4 + 3 * i)
      val own = quote(c.ownerColumn)
      b.append(s", d_$i as (\n  delete from ${e.quotedTable} c using guard g, jsonb_array_elements_text($$$pd::jsonb) d(id)\n")
      b.append(s"  where c.$own = g.${r.id.quoted} and c.${e.id.quoted} = d.id::uuid\n  returning 1\n)")
      b.append(s", u_$i as (\n  update ${e.quotedTable} c set \"position\" = case when x.m ? 'position' then x.\"position\" else c.\"position\" end")
      for col <- e.written do b.append(s",\n    ${col.quoted} = case when x.m ? '${col.column}' then x.${col.quoted} else c.${col.quoted} end")
      b.append(s"\n  from guard g, jsonb_to_recordset($$$pu::jsonb) as x${recordset(e, Seq("m jsonb", "\"position\" int4"), ec)}\n")
      b.append(s"  where c.$own = g.${r.id.quoted} and c.${e.id.quoted} = x.${e.id.quoted}\n  returning 1\n)")
      b.append(s", i_$i as (\n  insert into ${e.quotedTable} (${(ec.map(_.quoted) ++ Seq(own, "\"position\"")).mkString(", ")})\n")
      b.append(s"  select ${ec.map(x => s"x.${x.quoted}").mkString(", ")}, g.${r.id.quoted}, x.\"position\"\n")
      b.append(s"  from guard g, jsonb_to_recordset($$$pi::jsonb) as x${recordset(e, Seq("\"position\" int4"), ec)}\n")
      b.append("  returning 1\n)")
    val checks = r.collections.indices.flatMap { i =>
      Seq(s"(select count(*) from d_$i) = jsonb_array_length($$${2 + 3 * i}::jsonb)",
          s"(select count(*) from u_$i) = jsonb_array_length($$${3 + 3 * i}::jsonb)",
          s"(select count(*) from i_$i) = jsonb_array_length($$${4 + 3 * i}::jsonb)")
    }
    b.append(s"\nselect case when not exists (select 1 from guard) then null\n")
    b.append(s"  else error_on_null(case when ${(Seq("true") ++ checks).mkString("\n    and ")}\n")
    b.append(s"    then (select ${answer("g")} from guard g) end)::text end")
    b.toString

  /** A delete (4.4): the version guard; the elements go by `ON DELETE CASCADE`. No row: stale or gone. */
  val delete: String =
    s"delete from ${root.quotedTable} where ${root.id.quoted} = $$1::uuid and ${root.version.get.quoted} = $$2::int8 returning ${root.id.quoted}::text"

  /** The lock of a locking load (4.5): on the root row, before the load. */
  val lock: String =
    s"select ${root.id.quoted}::text from ${root.quotedTable} where ${root.id.quoted} = $$1::uuid for no key update"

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
    val elements = r.collections.map { c =>
      val e = c.element
      s"create table ${e.quotedTable} (${e.id.quoted} uuid primary key, ${quote(c.ownerColumn)} uuid not null references ${r.quotedTable} on delete cascade, " +
        s"\"position\" int4 not null${e.data.map(x => ", " + colDef(x)).mkString}, " +
        s"unique (${quote(c.ownerColumn)}, \"position\") deferrable initially immediate)"
    }
    rootDdl +: elements
