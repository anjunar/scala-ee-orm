package com.anjunar.scalaee.orm.core

import com.anjunar.scalaee.orm.{Column, Index, MappingException, SchemaId, SchemaIds, Unique, UniqueAcrossSpaces, UniqueAcrossTenants}
import com.anjunar.scalaee.orm.core.Mapping.quote
import com.anjunar.scalaee.property.resolution.LogicalProperty
import com.anjunar.scalaee.reflection.ClassDescriptor

// The schema as the mapping implies it (docs/ARCHITECTURE.md 9): tables, columns, constraints and indexes, each with
// a deterministic name, and the stable ids of `@SchemaId`. The schema module compares it with a database; the
// laboratory and the tests create it. Types are PostgreSQL's canonical names (`format_type`), so that a comparison
// with the catalogue is a comparison of strings.

/** A column. `id` is its `@SchemaId`; `source` the member it comes from (`Order.status`). */
final case class ColumnDef(name: String, sqlType: String, nullable: Boolean, default: Option[String], id: Option[String],
                           source: String)

enum ConstraintKind:
  case PrimaryKey, ForeignKey, Unique, Check

/** A constraint. `values` are a check's admitted values (an enum's cases); `source` the member the mapper maps a
  * violation back to (4.6).
  */
final case class ConstraintDef(
    name: String,
    kind: ConstraintKind,
    columns: Vector[String],
    references: Option[String] = None,
    cascade: Boolean = false,
    deferrable: Boolean = false,
    values: Vector[String] = Vector.empty,
    source: String = "",
    expression: Option[String] = None,
    referenceColumns: Vector[String] = Vector.empty
):
  /** The clause of `create table` or `alter table … add`. */
  def clause: String =
    val cols = columns.map(quote).mkString(", ")
    val body = kind match
      case ConstraintKind.PrimaryKey => s"primary key ($cols)"
      case ConstraintKind.ForeignKey =>
        // two columns: a tenant's foreign key, `(tenant, x)` to `(tenant, id)` (8.1); three: a space's,
        // `(tenant, space, x)` to `(tenant, space, id)` (8.1.1)
        val target =
          if referenceColumns.nonEmpty then referenceColumns.map(quote).mkString(", ")
          else if columns.size == 3 then "\"tenant\", \"space\", \"id\""
          else if columns.size == 2 then "\"tenant\", \"id\""
          else "\"id\""
        s"foreign key ($cols) references ${quote(references.get)} ($target)${if cascade then " on delete cascade" else ""}"
      case ConstraintKind.Unique =>
        s"unique ($cols)${if deferrable then " deferrable initially immediate" else ""}"
      case ConstraintKind.Check =>
        expression match
          case Some(sql) => s"check ($sql)"
          case None => s"check (${quote(columns.head)} in (${values.map(v => "'" + v.replace("'", "''") + "'").mkString(", ")}))"
    s"constraint ${quote(name)} $body"

/** A plain index (not one that backs a constraint). */
final case class IndexDef(name: String, columns: Vector[String])

/** A table. `id` is the class's `@SchemaId`; `source` the class it comes from. */
final case class TableDef(name: String, id: Option[String], columns: Vector[ColumnDef], constraints: Vector[ConstraintDef],
                          indexes: Vector[IndexDef], source: String):
  def column(name: String): Option[ColumnDef] = columns.find(_.name == name)

final case class SchemaDef(tables: Vector[TableDef]):
  def table(name: String): Option[TableDef] = tables.find(_.name == name)

  /** The statements that create it in an empty database: the tables with their keys, unique and check constraints,
    * then the foreign keys (a reference may point at a table created later, or round), the indexes and the comments
    * that carry the stable ids.
    */
  def create: Vector[String] =
    val tablesDdl = tables.map { t =>
      val cols  = t.columns.map(Schema.columnClause)
      val inner = t.constraints.filterNot(_.kind == ConstraintKind.ForeignKey).map(_.clause)
      s"create table ${quote(t.name)} (${(cols ++ inner).mkString(", ")})"
    }
    val fks = for t <- tables; c <- t.constraints if c.kind == ConstraintKind.ForeignKey yield
      s"alter table ${quote(t.name)} add ${c.clause}"
    val idx = for t <- tables; i <- t.indexes yield Schema.createIndex(t.name, i)
    val comments = tables.flatMap(Schema.comments)
    tablesDdl ++ fks ++ idx ++ comments

object Schema:
  /** The prefix of a comment that carries a stable id. */
  val IdPrefix = "scala-ee-orm id="

  def columnClause(c: ColumnDef): String =
    s"${quote(c.name)} ${c.sqlType}${if c.nullable then "" else " not null"}${c.default.fold("")(d => s" default $d")}"

  def createIndex(table: String, i: IndexDef): String =
    s"create index ${quote(i.name)} on ${quote(table)} (${i.columns.map(indexKey).mkString(", ")})"

  /** An index's key in DDL: a column, or (1.1, WP2) a localized column in one locale, written `title ->> 'de'` in
    * [[IndexDef]]`.columns` and `("title" ->> 'de')` in DDL, the same on PostgreSQL and SQLite.
    */
  def indexKey(key: String): String = localeKey(key) match
    case Some((col, l)) => s"(${quote(col)} ->> '${l.replace("'", "''")}')"
    case None           => quote(key)

  private val LocaleKey = """(.+) ->> '(.+)'""".r

  /** A localized column's key in one locale, `title ->> 'de'`, as its column and locale. */
  def localeKey(key: String): Option[(String, String)] = key match
    case LocaleKey(col, l) => Some((col, l.replace("''", "'")))
    case _                 => None

  /** The key of `column` in `locale` as [[IndexDef]] holds it. */
  def localeKeyOf(column: String, locale: String): String = s"$column ->> '${locale.replace("'", "''")}'"

  def comments(t: TableDef): Vector[String] =
    t.id.map(id => s"comment on table ${quote(t.name)} is '${IdPrefix}${id.replace("'", "''")}'").toVector ++
      t.columns.flatMap(c => c.id.map(id => s"comment on column ${quote(t.name)}.${quote(c.name)} is '${IdPrefix}${id.replace("'", "''")}'"))

  /** PostgreSQL's canonical name of a type the mapping writes in its short form. */
  def canonical(sqlType: String): String = sqlType match
    case t if t.endsWith("[]") => canonical(t.dropRight(2)) + "[]"
    case "int4"                => "integer"
    case "int8"                => "bigint"
    case "float8"              => "double precision"
    case "bool"                => "boolean"
    case "timestamptz"         => "timestamp with time zone"
    case "timestamp"           => "timestamp without time zone"
    case "time"                => "time without time zone"
    // precision 6 is the default: the catalogue of a schema Hibernate made says it (1.1, WP18)
    case "timestamp(6) with time zone"    => "timestamp with time zone"
    case "timestamp(6) without time zone" => "timestamp without time zone"
    case "time(6) without time zone"      => "time without time zone"
    case other                 => other

  /** A name of at most 63 bytes, PostgreSQL's limit: a longer one is cut and given a hash, so that it stays unique. */
  def name(parts: String*): String =
    val n = parts.mkString("_")
    if n.length <= 63 then n
    else
      val h = Integer.toHexString(n.hashCode)
      n.take(62 - h.length) + "_" + h

  /** The schema of the aggregates of `roots` and of their owned entities. */
  def derive(mapping: Mapping, roots: Seq[ClassDescriptor[?]]): SchemaDef = derive(mapping, roots, Nil)

  /** [[derive]] for a database of `locales`: a localized member with `@Localized(indexed = true)` gets an index per locale
    * on its value there (1.1, WP2).
    */
  def derive(mapping: Mapping, roots: Seq[ClassDescriptor[?]], locales: Seq[String]): SchemaDef =
    val ms = roots.map(r => mapping.of(r).base).toVector.distinctBy(_.descriptor.id.value)
    for m <- ms if !m.isRoot do throw new MappingException(s"${m.descriptor.name} is not a Root; the schema is derived from roots")
    val tables = ms.flatMap(m => m +: m.tree.map(_.element)).distinctBy(_.descriptor.id.value)
    val links  = tables.flatMap(m => if m.isVariant then Vector.empty else m.links).distinctBy(_.table)
    val all    = tables.map(_.table) ++ links.map(_.table)
    val dup    = all.groupBy(identity).collect { case (t, xs) if xs.size > 1 => t }
    if dup.nonEmpty then throw new MappingException(s"two classes or many-to-many members map to the table ${dup.head}")
    val schema = SchemaDef(tables.map(table(mapping, _, locales)) ++ links.map(linkTable))
    val ids    = schema.tables.flatMap(_.id)
    for (id, n) <- ids.groupBy(identity).view.mapValues(_.size) if n > 1 do
      throw new MappingException(s"@SchemaId(\"$id\") is on two classes (9)")
    for t <- schema.tables; c <- t.constraints if c.kind == ConstraintKind.ForeignKey && schema.table(c.references.get).isEmpty do
      throw new MappingException(s"${c.source}: references ${c.references.get}, which is not among the roots of the schema")
    schema

  private def annotation[A](p: LogicalProperty[Any])(using ct: scala.reflect.ClassTag[A]): Option[A] =
    p.annotations.iterator.flatMap(_.instance).collectFirst { case a: A => a }

  /** The name of the unique key (or primary key) of `table` on exactly `columns`, among the mappings derived so far:
    * for a database that names only the columns (1.1, WP13).
    */
  private[orm] def uniqueKeyOn(mapping: Mapping, table: String, columns: Vector[String], locales: Seq[String]): Option[String] =
    mapping.known.iterator.filter(_.table == table)
      .flatMap(m => scala.util.Try(this.table(mapping, m, locales)).toOption)
      .flatMap(_.constraints.find(k => (k.kind == ConstraintKind.Unique || k.kind == ConstraintKind.PrimaryKey) &&
        k.columns.toSet == columns.toSet && k.columns.size == columns.size).map(_.name))
      .nextOption()

  /** The column of a space (8.1.1), with the space of the rows that another program writes without one. */
  private def spaceColumn(e: EntityMapping, source: String): ColumnDef =
    ColumnDef(Statements.SpaceColumn, "uuid", nullable = false, e.defaultSpace.map(s => s"'$s'::uuid"), None, s"$source (8.1.1)")

  private def table(mapping: Mapping, e: EntityMapping, locales: Seq[String]): TableDef =
    val t        = e.table
    val cls      = e.descriptor.name
    val parent   = e.parent
    // the stable ids of the ORM's own columns, on the class or a base (WP13, A-O11)
    val keyIds   = e.descriptor.annotation[SchemaIds]
    val idCol    = ColumnDef(e.id.column, "uuid", nullable = false, None, keyIds.map(_.id).filter(_.nonEmpty), s"$cls.id")
    val version  = e.version.map(v => ColumnDef(v.column, "bigint", nullable = false, None,
      keyIds.map(_.version).filter(_.nonEmpty), s"$cls.version")).toVector
    val tenant   = e.tenantScoped
    val tenantCol = if tenant then Vector(ColumnDef(Statements.TenantColumn, "text", nullable = false, None, None, s"$cls (8.1)")) else Vector.empty
    val space    = e.spaceScoped
    val spaceCol = if space then Vector(spaceColumn(e, cls)) else Vector.empty
    val disc     = e.discriminatorColumn.toVector.map(d => ColumnDef(d, "text", nullable = false, None, None, s"$cls (3.5)"))
    val owner    = parent.toVector.map(p => ColumnDef(p.ownerColumn, "uuid", nullable = false, None, None, p.path))
    val position = parent.filter(_.ordered).toVector.map(p => ColumnDef("position", "integer", nullable = false, None, None, p.path))
    val data = e.data.map { c =>
      val default = if c.generated && (c.codec.sqlType == "timestamptz" || c.codec.sqlType == "timestamp") then Some("now()") else None
      // a localized text is a jsonb object by locale (8.2); a column only some variants have is nullable (3.5)
      val sqlType  = if c.localized then "jsonb" else sized(c, canonical(c.codec.sqlType), s"$cls.${c.name}")
      val nullable = (c.codec.nullable && !c.required) || !e.ownsColumn(c.column)
      ColumnDef(c.column, sqlType, nullable, default, annotation[SchemaId](c.property).map(_.id), s"$cls.${c.name}")
    }
    val columns = (idCol +: version) ++ tenantCol ++ spaceCol ++ disc ++ owner ++ position ++ data
    for (n, k) <- columns.groupBy(_.name).view.mapValues(_.size) if k > 1 do
      throw new MappingException(s"$cls: two members map to the column $n of $t")
    for (id, k) <- columns.flatMap(_.id).groupBy(identity).view.mapValues(_.size) if k > 1 do
      throw new MappingException(s"$cls: @SchemaId(\"$id\") is on two members (9)")

    val pk = ConstraintDef(name(t, "pkey"), ConstraintKind.PrimaryKey, Vector(e.id.column), source = s"$cls.${e.id.name}")
    // a tenant's rows: unique (tenant, id), the target of its foreign keys, so that no row names another tenant's (8.1)
    val tenantKey = if tenant then Vector(ConstraintDef(name(t, "tenant", e.id.column, "key"), ConstraintKind.Unique,
      Vector(Statements.TenantColumn, e.id.column), source = s"$cls (8.1)")) else Vector.empty
    // a space's rows (8.1.1): unique (tenant, space, id) too, the target of the foreign keys between tables with a space.
    // The tenant's key stays: a row without a space may name one with a space, by `(tenant, id)`
    val spaceKey = if space then Vector(ConstraintDef(name(t, "space", e.id.column, "key"), ConstraintKind.Unique,
      Vector(Statements.TenantColumn, Statements.SpaceColumn, e.id.column), source = s"$cls (8.1.1)")) else Vector.empty
    /** The leading columns a foreign key of this table shares with `target`'s: its tenant, its space. */
    def scope(target: EntityMapping): Vector[String] =
      if !tenant || !target.tenantScoped then Vector.empty
      else if space && target.spaceScoped then Vector(Statements.TenantColumn, Statements.SpaceColumn)
      else Vector(Statements.TenantColumn)
    def keyed(col: String, target: EntityMapping): Vector[String] = scope(target) :+ col
    def targetKey(target: EntityMapping): Vector[String] =
      if target.id.column == "id" then Vector.empty else scope(target) :+ target.id.column
    val discCheck = e.discriminatorColumn.toVector.map(d => ConstraintDef(name(t, d, "check"), ConstraintKind.Check, Vector(d),
      values = e.variants.flatMap(_.discriminatorValue), source = s"$cls (3.5)"))
    val ownership = parent.toVector.flatMap { p =>
      val fk  = ConstraintDef(name(t, p.ownerColumn, "fkey"), ConstraintKind.ForeignKey, keyed(p.ownerColumn, p.owner),
        Some(p.owner.table), cascade = true, source = p.path, referenceColumns = targetKey(p.owner))
      val key = p.holding match
        case Holding.List => Vector(ConstraintDef(name(t, p.ownerColumn, "position", "key"), ConstraintKind.Unique,
            Vector(p.ownerColumn, "position"), deferrable = true, source = p.path))
        case Holding.One => Vector(ConstraintDef(name(t, p.ownerColumn, "key"), ConstraintKind.Unique,
            Vector(p.ownerColumn), deferrable = true, source = p.path))
        case Holding.Set => Vector.empty
      fk +: key
    }
    def base(c: Codec): Codec = c match
      case o: Codec.Optional => base(o.inner)
      case other             => other
    val references = e.data.flatMap { c =>
      base(c.codec) match
        case r: Codec.Reference =>
          val target = mapping.of(r.target)
          Some(ConstraintDef(name(t, c.column, "fkey"), ConstraintKind.ForeignKey, keyed(c.column, target),
            Some(target.table), source = s"$cls.${c.name}", referenceColumns = targetKey(target)))
        case _ =>
          // a plain id naming another aggregate's entity (1.1, WP19, D-S1): a key the database keeps, never loaded
          c.references.map { (sym, cascade) =>
            val target = mapping.of(sym)
            ConstraintDef(name(t, c.column, "fkey"), ConstraintKind.ForeignKey, keyed(c.column, target),
              Some(target.table), cascade = cascade, source = s"$cls.${c.name}", referenceColumns = targetKey(target))
          }
    }
    val enumChecks = e.data.flatMap { c =>
      base(c.codec) match
        case en: Codec.EnumText if !c.localized => // a localized enum's jsonb holds its names by locale (D-I4)
          Some(ConstraintDef(name(t, c.column, "check"), ConstraintKind.Check, Vector(c.column), values = en.caseNames,
            source = s"$cls.${c.name}"))
        case _ => None
    }
    def columnOfPath(path: Vector[String], pos: String, what: String): String =
      val member = path.mkString(".")
      val where = if pos.nonEmpty then pos else cls
      e.columns.find(_.name == member).map(_.column).orElse(columns.find(_.name == member).map(_.name)).getOrElse(
        throw new MappingException(s"$where: the $what names $member, which is neither a member nor a column of $t"))
    val ruleChecks = e.definition.toVector.flatMap(_.checkDefinitions).map { chk =>
      val checkCols = chk.paths.map(columnOfPath(_, chk.position, s"check '${chk.name}'")).distinct
      val sql = chk.render(p => quote(columnOfPath(p, chk.position, s"check '${chk.name}'")))
      val src = if chk.position.nonEmpty then chk.position else s"$cls.${chk.name}"
      ConstraintDef(chk.name, ConstraintKind.Check, checkCols, source = src, expression = Some(sql))
    }
    val checks = enumChecks ++ ruleChecks
    // a class's composite indexes and unique keys (WP13, A-O4): members by name, or columns of the table
    def resolve(what: String, members: Seq[String], pos: String = ""): Vector[String] =
      val where = if pos.nonEmpty then pos else cls
      if members.isEmpty then throw new MappingException(s"$where: a class's $what names its members")
      members.toVector.map(m => e.data.find(_.name == m).map(_.column).orElse(columns.find(_.name == m).map(_.name)).getOrElse(
        throw new MappingException(s"$where: the $what names $m, which is neither a member nor a column of $t")))
    val programmatic = e.definition.toVector.flatMap(_.indexDefinitions).map { index =>
      val members = index.paths.map(_.mkString("."))
      val cols = resolve(if index.unique then "unique" else "index", members, index.position)
      (index, cols)
    }
    val classAnns = e.descriptor.annotations.iterator.flatMap(_.instance).toVector
    val composite = classAnns.collect { case i: Index => i }.map { i =>
      val cols = resolve("@Index", i.members)
      IndexDef(if i.name.nonEmpty then i.name else name((t +: cols :+ "idx")*), cols)
    } ++ programmatic.filterNot(_._1.unique).map { (i, cols) =>
      IndexDef(if i.name.nonEmpty then i.name else name((t +: cols :+ "idx")*), cols)
    }
    def withTenant(cols: Vector[String]) = if tenant && !cols.contains(Statements.TenantColumn) then Statements.TenantColumn +: cols else cols
    // a unique key is a space's (8.1.1): led by the tenant and the space, each where the key does not place it itself
    def withSpace(cols: Vector[String]) =
      if space && !cols.contains(Statements.SpaceColumn) then
        val rest = cols.filterNot(_ == Statements.TenantColumn)
        if cols.headOption.contains(Statements.TenantColumn) || rest.size == cols.size then
          Vector(Statements.TenantColumn, Statements.SpaceColumn) ++ rest
        else Statements.SpaceColumn +: cols
      else withTenant(cols)
    def uniqueKey(n: String, cols: Vector[String], src: String) =
      ConstraintDef(if n.nonEmpty then n else name((t +: cols :+ "key")*), ConstraintKind.Unique, cols, source = src)
    def onMember(c: ColumnMapping, what: String, n: String, members: Seq[String], key: Vector[String] => Vector[String]) =
      if members.nonEmpty then throw new MappingException(s"$cls.${c.name}: $what on a member is its column; a composite key goes on the class")
      uniqueKey(n, key(Vector(c.column)), s"$cls.${c.name}")
    val uniques =
      e.data.flatMap(c => annotation[Unique](c.property).map(u => onMember(c, "@Unique", u.name, u.members, withSpace))) ++
        e.data.flatMap(c => annotation[UniqueAcrossSpaces](c.property).map(u => onMember(c, "@UniqueAcrossSpaces", u.name, u.members, withTenant))) ++
        e.data.flatMap(c => annotation[UniqueAcrossTenants](c.property).map(u => onMember(c, "@UniqueAcrossTenants", u.name, u.members, identity))) ++
        classAnns.collect { case u: Unique => u }.map(u => uniqueKey(u.name, withSpace(resolve("@Unique", u.members)), cls)) ++
        classAnns.collect { case u: UniqueAcrossSpaces => u }.map(u => uniqueKey(u.name, withTenant(resolve("@UniqueAcrossSpaces", u.members)), cls)) ++
        classAnns.collect { case u: UniqueAcrossTenants => u }.map(u => uniqueKey(u.name, resolve("@UniqueAcrossTenants", u.members), cls)) ++
        programmatic.filter(_._1.unique).map { (u, cols) =>
          uniqueKey(u.name, withSpace(cols), if u.position.nonEmpty then u.position else cls)
        }
    // indexes: every foreign key's columns that no key or composite index of the table already leads with, in the same
    // order, the tenant included (F-C4-10: (tenant, video_id) next to a unique (tenant, video_id, …) is only a cost on
    // every write); and every @Index member
    val leading = ownership.filter(_.kind == ConstraintKind.Unique).map(_.columns.head).toSet
    val covering = ((pk +: tenantKey) ++ spaceKey ++ ownership ++ uniques).filter(k => k.kind == ConstraintKind.Unique || k.kind == ConstraintKind.PrimaryKey)
      .map(_.columns) ++ composite.map(_.columns)
    val fkIdx = (ownership ++ references).filter(_.kind == ConstraintKind.ForeignKey).map(_.columns)
      .filterNot(cols => leading(cols.last) || covering.exists(_.startsWith(cols)))
      .map(cols => IndexDef(name(t, cols.last, "idx"), cols))
    val asked = e.data.flatMap(c => annotation[Index](c.property).map(i => (c.column, i.name)))
      .filterNot((col, _) => fkIdx.exists(_.columns.last == col))
      .map((col, n) => IndexDef(if n.nonEmpty then n else name(t, col, "idx"), Vector(col)))
    val byLocale = for c <- e.data if c.localized && c.localeIndexed; l <- locales yield
      IndexDef(name(t, c.column, l.map(ch => if ch.isLetterOrDigit then ch.toLower else '_'), "idx"), Vector(localeKeyOf(c.column, l)))
    val constraints = (pk +: tenantKey) ++ spaceKey ++ ownership ++ uniques ++ references ++ discCheck ++ checks
    for (n, k) <- constraints.groupBy(_.name).view.mapValues(_.size) if k > 1 do
      throw new MappingException(s"$cls: two keys of $t are named $n")
    TableDef(t, e.descriptor.annotation[SchemaId].map(_.id), columns, constraints, fkIdx ++ asked ++ composite ++ byLocale, cls)

  /** A text column with `@Column(length = n)` is `character varying(n)`, a decimal one with
    * `@Column(precision = p, scale = s)` `numeric(p,s)` (WP13, A-O4), in PostgreSQL's canonical names; 0 is no size.
    */
  private def sized(c: ColumnMapping, sqlType: String, where: String): String =
    val size = c.declaredLength.map { length =>
      if length <= 0 then throw new MappingException(s"$where: column length must be positive")
      new Column(length = length)
    }.orElse(annotation[Column](c.property).filter(a => a.length != 0 || a.precision != 0 || a.scale != 0))
    size match
      case None => sqlType
      case Some(a) if a.length != 0 && (a.precision != 0 || a.scale != 0) =>
        throw new MappingException(s"$where: @Column's length and precision exclude each other")
      case Some(a) if a.length != 0 =>
        if sqlType != "text" then throw new MappingException(s"$where: @Column(length) is for a text member, not $sqlType")
        if a.length < 0 then throw new MappingException(s"$where: @Column(length = ${a.length}) is not positive")
        s"character varying(${a.length})"
      case Some(a) =>
        if sqlType != "numeric" then throw new MappingException(s"$where: @Column(precision, scale) is for a decimal member, not $sqlType")
        if a.precision <= 0 || a.scale < 0 then
          throw new MappingException(s"$where: @Column(precision = ${a.precision}, scale = ${a.scale}) is out of range")
        if a.scale > a.precision then throw new MappingException(s"$where: @Column's scale ${a.scale} exceeds its precision ${a.precision}")
        s"numeric(${a.precision},${a.scale})"

  /** The link table of a many-to-many member (1.1, WP11): the owner's and the target's keys, the tenant where the owner's
    * aggregate has one; its key is the pair, the owner's rows go with the owner (cascade), a linked target stays until
    * the link is removed; an index on the target's column serves queries and the target's deletes.
    */
  private def linkTable(l: LinkMapping): TableDef =
    val t      = l.table
    val o      = l.owner
    val target = l.target
    val tenant = o.tenantScoped
    val space  = o.spaceScoped
    val src    = l.path
    val spaceCol = if space then Vector(spaceColumn(o, src)) else Vector.empty
    val tenantCol = if tenant then Vector(ColumnDef(Statements.TenantColumn, "text", nullable = false, None, None, s"$src (8.1)")) else Vector.empty
    val columns = tenantCol ++ spaceCol ++ Vector(ColumnDef(l.ownerColumn, "uuid", nullable = false, None, None, src)) ++
      l.positionColumn.map(p => ColumnDef(p, "integer", nullable = false, None, None, src)) ++
      Vector(ColumnDef(l.targetColumn, "uuid", nullable = false, None, None, src))
    // the column of a space only where the aggregate has one (8.1.1): another link table may name its own so
    if space && columns.count(_.name == Statements.SpaceColumn) > 1 then
      throw new MappingException(s"$src: the link table $t needs its column ${Statements.SpaceColumn} for the space (8.1.1); name the owner's, the target's or the position column otherwise with @JoinTable or @OrderColumn")
    def keyed(col: String, to: EntityMapping): Vector[String] =
      if !tenant || !to.tenantScoped then Vector(col)
      else if space && to.spaceScoped then Vector(Statements.TenantColumn, Statements.SpaceColumn, col)
      else Vector(Statements.TenantColumn, col)
    val pk   = ConstraintDef(name(t, "pkey"), ConstraintKind.PrimaryKey,
      Vector(l.ownerColumn, l.positionColumn.getOrElse(l.targetColumn)), source = src)
    val own  = ConstraintDef(name(t, l.ownerColumn, "fkey"), ConstraintKind.ForeignKey, keyed(l.ownerColumn, o), Some(o.table),
      cascade = true, source = src)
    val tgt  = ConstraintDef(name(t, l.targetColumn, "fkey"), ConstraintKind.ForeignKey, keyed(l.targetColumn, target),
      Some(target.table), source = src)
    TableDef(t, None, columns, Vector(pk, own, tgt), Vector(IndexDef(name(t, l.targetColumn, "idx"), keyed(l.targetColumn, target))), src)
