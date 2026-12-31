package com.anjunar.scalaee.orm.sqlite

import com.anjunar.scalaee.orm.core.{AggregateStatements, Codec, CollectionMapping, ColumnMapping, EntityMapping, LinkMapping, Statements, WriteCheck, WriteStep}
import com.anjunar.scalaee.orm.core.Mapping.quote

/** SQLite's statement texts of a root's aggregate (14.4): the statements of PostgreSQL's (5.1, 5.2, 4.4) for a database
  * without data-modifying CTEs and without an assertion function. A save is a list of steps (`WriteStep`) that the
  * session runs in one transaction and checks one by one: the roots' statement answers a row per written root, every
  * child statement a row per row it touched, and a count that differs from the diff undoes the save (5.4).
  *
  * Parameters are the session's, unchanged: JSON text, read with `json_each` and `->>`. Every step gets all of them
  * (`?1` the roots, then per collection of the tree its parts) and uses those it names. Values are stored as SQLite
  * has them (Sqlite.columnType): a UUID, a date, a `numeric` as text; an instant as text of a fixed width in UTC
  * (`2026-12-08T09:52:13.603000000Z`), so that text order is time order; arrays and maps as JSON text.
  *
  * A child statement accepts only owners reachable from the guarded roots at the time it runs (the roots of `?1`,
  * which the first step wrote, and their rows below, including those an earlier step of the save inserted): a forged
  * owner or child id changes a count, and the session undoes the save.
  */
private[orm] final class SqliteStatements(val root: EntityMapping, locales: Seq[String] = Nil) extends AggregateStatements:
  require(root.isRoot && !root.isVariant)
  import Statements.Locale
  import SqliteStatements.*

  /** The columns of the aggregate's scope and what an insert writes there: its tenant (8.1), its space (8.1.1). */
  private val scope: Seq[(String, String)] = Statements.scopeColumns(root)
  private val scopeCols   = scope.map(_._1)
  private val scopeValues = scope.map(_._2)
  private def scoped(alias: String): String = Statements.inScope(root, alias).map(" and " + _).mkString

  /** A column's value in a JSON row: a localized one in the session's locale (8.2), JSON text as JSON. */
  private def value(alias: String, c: ColumnMapping): String =
    if c.localized then Sqlite.localizedRead(s"$alias.${c.quoted}", Statements.languages(c, locales), !c.codec.nullable)
    else if isJson(c.codec) then s"json($alias.${c.quoted})"
    else s"$alias.${c.quoted}"

  /** A column's new value from the JSON object `x.value`, for an insert. */
  private def inserted(c: ColumnMapping): String =
    val v = field("x.value", c.column, c.codec)
    if c.localized then
      s"case when $v is null then null when ${edited(c)} then json($v) else json_object($Locale, $v) end"
    else v

  /** A column's new value over the row `o`, for an update: a localized one changes its locale only. */
  private def updated(o: String, c: ColumnMapping): String =
    val v = field("x.value", c.column, c.codec)
    if c.localized then
      val p = s"'$$.\"' || $Locale || '\"'"
      s"case when ${edited(c)} then json($v) when $v is null then json_remove(coalesce($o.${c.quoted}, '{}'), $p) else json_set(coalesce($o.${c.quoted}, '{}'), $p, $v) end"
    else v

  /** Whether a localized column's field holds every locale's values (the editor, WP2) rather than the session's. */
  private def edited(c: ColumnMapping): String = s"json_type(x.value, '$$.${label(c.column)}') = 'object'"

  /** Whether the mask `x.value ->> 'm'` names a column. */
  private def masked(column: String): String = s"json_type(x.value, '$$.m.${label(column)}') is not null"

  val tree: Vector[CollectionMapping] = root.tree

  /** The JSON row of an entity: its columns, then each owned to-one entity's row or NULL (4.2). */
  private def row(alias: String, m: EntityMapping, last: String = ""): String =
    val cols  = m.columns.map(c => if Codec.deferredOf(c.codec).isDefined then Statements.deferredRead(alias, m, c) else value(alias, c)) ++
      m.discriminatorColumn.map(d => s"$alias.${quote(d)}")
    val eager = m.eager.zipWithIndex.map { (c, k) =>
      val a = s"${alias}_$k"
      val e = c.element
      // json(…): a subquery's JSON loses its subtype, json() gives it back, so that the row nests it as JSON
      s"json((select ${row(a, e)} from ${e.quotedTable} $a where $a.${quote(c.ownerColumn)} = $alias.${m.id.quoted}))"
    }
    (cols ++ eager).mkString("json_array(", ", ", s"$last)")

  /** A root's row: with its space at the end where the session reads every one (8.1.1). */
  private def rootRowOf(alias: String): String = row(alias, root, if root.spaceScoped then Statements.rowSpace(alias) else "")

  val rootRow: String = rootRowOf("r")

  def rootRowAt(alias: String): String = if alias == "r" then rootRow else rootRowOf(alias)

  val loadRoots: String =
    s"select $rootRow from ${root.quotedTable} r where r.${root.id.quoted} in (select value from json_each(?1))${scoped("r")}"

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
    c.path -> s"""select json_array(o0.${c.owner.id.quoted}, $ra.${root.version.get.quoted},
       |  json(case when c.${e.id.quoted} is null then null else ${row("c", e)} end))
       |from $from left join ${e.quotedTable} c on c.${quote(c.ownerColumn)} = o0.${c.owner.id.quoted}
       |where o0.${c.owner.id.quoted} in (select value from json_each(?1))${scoped(ra)} order by o0.${c.owner.id.quoted}, $order""".stripMargin
  }.toMap

  def loadCollection(c: CollectionMapping): String =
    loads.getOrElse(c.path, throw new IllegalArgumentException(s"${c.path} is not a loadable collection of ${root.descriptor.name}"))


  /** `[id, version, generated columns…]` of a written root, in `RETURNING` (which names the target's own columns). */
  private val answer: String =
    (Seq(root.id.quoted, root.version.get.quoted) ++ root.generated.map(c => if isJson(c.codec) then s"json(${c.quoted})" else c.quoted))
      .mkString("json_array(", ", ", ")")

  /** The ids of the roots of `?1`: every one written by the save's first step, or the save is over. */
  private val roots: String = s"select x.value ->> '$$.${label(root.id.column)}' from json_each(?1) x"

  /** The owners a row of `c` may name now: the roots of `?1` and the rows below them (14.4). */
  private def owners(c: CollectionMapping): String = c.owner.parent match
    case None    => roots
    case Some(p) => s"select o.${c.owner.id.quoted} from ${c.owner.quotedTable} o where o.${quote(p.ownerColumn)} in (${owners(p)})"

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
    l.path -> s"""select json_array(o0.${o.id.quoted}, $ra.${root.version.get.quoted}, k.${quote(l.targetColumn)})
       |from $from left join ${l.quotedTable} k on k.${quote(l.ownerColumn)} = o0.${o.id.quoted}${sorted(l)}
       |where o0.${o.id.quoted} in (select value from json_each(?1))${scoped(ra)} order by o0.${o.id.quoted}, ${linkOrder(l)}k.${quote(l.positionColumn.getOrElse(l.targetColumn))}""".stripMargin
  }.toMap

  override def loadLinks(l: LinkMapping): String =
    linkLoads.getOrElse(l.path, throw new IllegalArgumentException(s"${l.path} is not a many-to-many member of ${root.descriptor.name}"))

  /** The ids of `o`'s rows reachable from the roots of `?1` now (14.4). */
  private def idsOf(o: EntityMapping): String = o.parent match
    case None    => roots
    case Some(p) => s"select e.${o.id.quoted} from ${o.quotedTable} e where e.${quote(p.ownerColumn)} in (${owners(p)})"

  private val linkOwner  = s"x.value ->> '$$.${label("o")}'"
  private val linkTarget = s"x.value ->> '$$.${label("t")}'"
  private val linkPos    = s"x.value ->> '$$.${label("p")}'"

  /** The added links of member `j` (WP11), after every step of the tree: their owners exist by then. */
  private def linkInsertStep(j: Int, param: Int): WriteStep =
    val l    = links(j)
    val pos  = l.positionColumn.toSeq
    val into = (Seq(quote(l.ownerColumn), quote(l.targetColumn)) ++ pos.map(quote) ++ scopeCols).mkString(", ")
    val sel  = (Seq(linkOwner, linkTarget) ++ pos.map(_ => linkPos) ++ scopeValues).mkString(", ")
    WriteStep(
      s"""insert into ${l.quotedTable} ($into)
         |select $sel
         |from json_each(?$param) x
         |where ($linkOwner) in (${idsOf(l.owner)})
         |returning 1""".stripMargin,
      WriteCheck.Count(param - 1))

  /** The removed links of member `j` (WP11); a list's by position (WP11b). */
  private def linkDeleteStep(j: Int, param: Int): WriteStep =
    val l = links(j)
    val (key, value) = l.positionColumn.fold((quote(l.targetColumn), linkTarget))(p => (quote(p), linkPos))
    WriteStep(
      s"""delete from ${l.quotedTable}
         |where (${quote(l.ownerColumn)}, $key) in (select $linkOwner, $value from json_each(?$param) x)
         |  and ${quote(l.ownerColumn)} in (${idsOf(l.owner)})
         |returning 1""".stripMargin,
      WriteCheck.Count(param - 1))

  /** The positions of a list of references whose target changed (WP11b). */
  private def linkUpdateStep(j: Int, param: Int): WriteStep =
    val l = links(j)
    val p = quote(l.positionColumn.get)
    WriteStep(
      s"""update ${l.quotedTable} as k set ${quote(l.targetColumn)} = ($linkTarget)
         |from (select value from json_each(?$param)) x
         |where k.${quote(l.ownerColumn)} = ($linkOwner) and k.$p = ($linkPos) and k.${quote(l.ownerColumn)} in (${idsOf(l.owner)})
         |returning 1""".stripMargin,
      WriteCheck.Count(param - 1))

  private def insertStep(c: CollectionMapping, param: Int): WriteStep =
    val e    = c.element
    val ec   = Seq(e.id) ++ e.written
    val own  = quote(c.ownerColumn)
    val pos  = if c.ordered then Seq("\"position\"") else Nil
    val dc   = e.discriminatorColumn.toSeq
    val into = (ec.map(_.quoted) ++ Seq(own) ++ pos ++ dc.map(quote) ++ scopeCols).mkString(", ")
    val sel  = (ec.map(inserted) ++ Seq(s"x.value ->> '$$.${label("__owner")}'") ++ pos.map(_ => s"x.value ->> '$$.${label("position")}'") ++
      dc.map(d => s"x.value ->> '$$.${label(d)}'") ++ scopeValues).mkString(", ")
    // an element with `@Generated` members answers `[id, generated…]` (1.1, WP3)
    val returned =
      if e.generated.isEmpty then "1"
      else (e.id +: e.generated).map(x => if isJson(x.codec) then s"json(${x.quoted})" else x.quoted).mkString("json_array(", ", ", ")")
    WriteStep(
      s"""insert into ${e.quotedTable} ($into)
         |select $sel
         |from json_each(?$param) x
         |where (x.value ->> '$$.${label("__owner")}') in (${owners(c)})
         |returning $returned""".stripMargin,
      if e.generated.isEmpty then WriteCheck.Count(param - 1) else WriteCheck.Answered(param - 1))

  /** A new aggregate (5.2): the roots, then the new elements of each collection of the tree, each a step. */
  override val insertSteps: Vector[WriteStep] =
    val r    = root
    val dc   = r.discriminatorColumn.toSeq
    val cols = Seq(r.id.quoted, r.version.get.quoted) ++ dc.map(quote) ++ scopeCols ++ r.written.map(_.quoted)
    val vals = Seq(field("x.value", r.id.column, r.id.codec), "0") ++ dc.map(d => s"x.value ->> '$$.${label(d)}'") ++
      scopeValues ++ r.written.map(inserted)
    val first = WriteStep(
      s"""insert into ${r.quotedTable} (${cols.mkString(", ")})
         |select ${vals.mkString(", ")}
         |from json_each(?1) x
         |where true
         |returning $answer""".stripMargin,
      WriteCheck.Roots)
    (first +: tree.zipWithIndex.map((c, i) => insertStep(c, 2 + i))) ++ links.indices.map(j => linkInsertStep(j, 2 + tree.size + j))

  /** A save of aggregates that exist (5.2 with the masks of 5.3): the guard on the roots, then per collection of the
    * tree its deletes, updates and inserts, each a step. The guard is also the tenant's (8.1) and the space's (8.1.1).
    */
  override val updateSteps: Vector[WriteStep] =
    val r = root
    val v = r.version.get.quoted
    val sets = (s"$v = o.$v + 1" +: r.written.map(c => s"${c.quoted} = case when ${masked(c.column)} then ${updated("o", c)} else o.${c.quoted} end"))
      .mkString(",\n    ")
    val guard = WriteStep(
      s"""update ${r.quotedTable} as o set $sets
         |from (select value from json_each(?1)) x
         |where o.${r.id.quoted} = (x.value ->> '$$.${label(r.id.column)}') and o.$v = (x.value ->> '$$.${label("expected")}')${scoped("o")}
         |returning $answer""".stripMargin,
      WriteCheck.Roots)
    val children = tree.zipWithIndex.flatMap { (c, i) =>
      val e   = c.element
      val own = quote(c.ownerColumn)
      val (pd, pu, pi) = (2 + 3 * i, 3 + 3 * i, 4 + 3 * i)
      val idOf    = s"x.value ->> '$$.${label(e.id.column)}'"
      val ownerOf = s"x.value ->> '$$.${label("__owner")}'"
      val delete = WriteStep(
        s"""delete from ${e.quotedTable}
           |where (${e.id.quoted}, $own) in (select $idOf, $ownerOf from json_each(?$pd) x)
           |  and $own in (${owners(c)})
           |returning 1""".stripMargin,
        WriteCheck.Count(pd - 1))
      val pos     = if c.ordered then Seq("\"position\"") else Nil
      // a move within the aggregate (1.1, WP6): `__from` names the row's present owner, `__owner` the new one
      val fromOf  = s"coalesce(x.value ->> '$$.${label("__from")}', $ownerOf)"
      val assigns = Seq(s"$own = ($ownerOf)") ++
        pos.map(p => s"$p = case when ${masked("position")} then x.value ->> '$$.${label("position")}' else c.$p end") ++
        e.written.map(col => s"${col.quoted} = case when ${masked(col.column)} then ${updated("c", col)} else c.${col.quoted} end")
      val update = WriteStep(
          s"""update ${e.quotedTable} as c set ${assigns.mkString(",\n    ")}
             |from (select value from json_each(?$pu)) x
             |where c.${e.id.quoted} = ($idOf) and c.$own = $fromOf and c.$own in (${owners(c)}) and ($ownerOf) in (${owners(c)})
             |returning 1""".stripMargin,
          WriteCheck.Count(pu - 1))

      Vector(delete, update, insertStep(c, pi))
    }
    val lp = 2 + 3 * tree.size
    // per link: the deleted, the updated (a list's, WP11b) and the inserted rows
    val linked = links.indices.flatMap { j =>
      Vector(linkDeleteStep(j, lp + 3 * j)) ++ Option.when(links(j).ordered)(linkUpdateStep(j, lp + 3 * j + 1)) :+ linkInsertStep(j, lp + 3 * j + 2)
    }
    (guard +: children) ++ linked

  /** Not used: SQLite's writes are `insertSteps`. */
  def insert: String = insertSteps.head.sql
  /** Not used: SQLite's writes are `updateSteps`. */
  def update: String = updateSteps.head.sql

  val delete: String =
    s"delete from ${root.quotedTable} where ${root.id.quoted} = ?1 and ${root.version.get.quoted} = ?2${scoped(root.quotedTable)} returning ${root.id.quoted}"

  override val forceIncrement: String =
    val v = root.version.get.quoted
    s"update ${root.quotedTable} set $v = $v + 1 where ${root.id.quoted} = ?1 and $v = ?2${scoped(root.quotedTable)} returning $v"

  /** A locking load (4.5): SQLite has no row locks; the transaction holds the database's write lock from its start
    * (`BEGIN IMMEDIATE`, the sources'), so this only finds the root and answers its version (1.1, WP15).
    */
  val lock: String =
    s"select r.${root.version.get.quoted} from ${root.quotedTable} r where r.${root.id.quoted} = ?1${scoped("r")}"

private[orm] object SqliteStatements:
  /** A JSON path's label for a key: `"name"`, quoted for `'…'`. */
  def label(key: String): String = "\"" + key.replace("\"", "\\\"").replace("'", "''") + "\""

  /** The column's own kind: without `Option` and conversions (WP12). */
  def base(c: Codec): Codec = Codec.underlying(c)

  /** A column kept as JSON text: a value array, a map (3.4), a JSON document (WP12). */
  def isJson(c: Codec): Boolean = base(c) match
    case _: Codec.ArrayOf | _: Codec.JsonbMap | Codec.JsonValue | Codec.JsonText => true
    case _                                                                     => false

  /** The value of `key` in the JSON object `obj` as SQLite stores the codec's column (Sqlite.columnType). */
  def field(obj: String, key: String, codec: Codec): String =
    val p = s"'$$.${label(key)}'"
    base(codec) match
      // the number's own text, not a double: `numeric` is exact (JSON null is SQL NULL)
      case Codec.Numeric   => s"nullif($obj -> $p, 'null')"
      case Codec.Timestamp => Sqlite.instant(s"($obj ->> $p)")
      // a document as its JSON text, a string too (WP12)
      case Codec.JsonValue | Codec.JsonText => s"nullif($obj -> $p, 'null')"
      case _               => s"$obj ->> $p"
