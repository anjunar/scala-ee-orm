package com.anjunar.scalaee.orm.sqlite

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.core.{Codec, ColumnMapping, Compiled, CountingCompiled, EntityMapping, SqlQueryCompiler, Statements}

/** SQLite's leaves of the query language (7; 14.4): `?n` parameters cast to SQLite's types, `json_array`, `json_each`
  * for `isIn`, `json_set` and `json_remove` for a localized column, and bulk writes that answer a row per changed row.
  * A case-insensitive `like` compares `lower` of both sides (ASCII and what SQLite's `lower` knows); `like` itself is
  * case-sensitive, as the sources set `case_sensitive_like`. A `numeric` column is kept as exact text and compared,
  * ordered and selected as `real` in a query.
  */
private[orm] final class SqliteQueryCompiler(root: EntityMapping, locales: Seq[String] = Nil) extends SqlQueryCompiler(root, locales):

  override protected def cast(n: Int, sqlType: String): String = sqlType match
    case "int4" | "int8" | "bool"  => s"cast(?$n as integer)"
    case "float8" | "numeric"      => s"cast(?$n as real)"
    case _                         => s"?$n"

  override protected def paramText(v: String | Null, sqlType: String): String | Null =
    if v == null then null
    else sqlType match
      case "bool"        => if v == "true" then "1" else if v == "false" then "0" else v
      case "timestamptz" => SqliteQueryCompiler.instant(v)
      case _             => v

  override protected def placeholder(n: Int): String = "?" + n

  override protected def jsonArray(items: Seq[String]): String = items.mkString("json_array(", ", ", ")")

  override protected def asText(e: String): String = e
  /** No row locks: the write transaction holds the database's lock (1.1, WP15). */
  override protected def lockClause(wait: com.anjunar.scalaee.orm.LockWait, shared: Boolean): String = ""

  override protected def localized(column: String, c: ColumnMapping): String =
    Sqlite.localizedRead(column, Statements.languages(c, locales), !c.codec.nullable)

  override protected def inLocale(column: String, locale: String): String = s"($column ->> ('$$.\"' || $locale || '\"'))"

  override protected def columnSql(qualified: String, c: ColumnMapping): String =
    SqliteStatements.base(c.codec) match
      case Codec.Numeric                         => s"cast($qualified as real)"
      case _ if SqliteStatements.isJson(c.codec) => s"json($qualified)"
      case _                                     => qualified

  override protected def like(s: String, pattern: String, ci: Boolean): String =
    if ci then s"lower($s) like lower($pattern)" else s"$s like $pattern"

  override protected def among(s: String, codec: Codec, values: Vector[Json], param: (String | Null, String) => String): String =
    val stored = values.map {
      case Json.Bool(b)                                                       => Json.Num(if b then 1 else 0)
      case Json.Str(t) if SqliteStatements.base(codec) == Codec.Timestamp => Json.Str(SqliteQueryCompiler.instant(t))
      case other                                                              => other
    }
    s"$s in (select value from json_each(${param(Json.Arr(stored).render, "jsonb")}))"

  override protected def localizedSet(q: String, value: String): String =
    val p = s"'$$.\"' || ${Statements.Locale} || '\"'"
    s"$q = case when $value is null then json_remove(coalesce(t.$q, '{}'), $p) else json_set(coalesce(t.$q, '{}'), $p, $value) end"

  /** SQLite's storage classes for the mapping's types (1.1, WP15): integers, reals, the rest as text. */
  override protected def castExpr(e: String, sqlType: String): String = sqlType match
    case "int4" | "int8" | "bool" => s"cast($e as integer)"
    case "float8" | "numeric"     => s"cast($e as real)"
    case _                        => s"cast($e as text)"

  /** A value array is JSON text (3.4): its elements by `json_each` (1.1, WP15). */
  override protected def arrayHolds(array: String, value: String): String =
    s"exists (select 1 from json_each($array) where value = $value)"

  override protected def arrayLength(array: String): String = s"coalesce(json_array_length($array), 0)"

  /** Dates and times are ISO text (3.4; an instant with nine digits of fraction and `Z`): `strftime` reads them,
    * `%s` the whole seconds since 1970 (1.1, WP22, G1).
    */
  override protected def datePart(field: String, e: String, sqlType: String): String =
    val format = field match
      case "year"   => "%Y"
      case "month"  => "%m"
      case "day"    => "%d"
      case "hour"   => "%H"
      case "minute" => "%M"
      case "epoch"  => "%s"
      case other    => throw new IllegalArgumentException(s"no date part $other")
    s"cast(strftime('$format', $e) as integer)"

  /** SQLite's `max` and `min` answer NULL where an argument is NULL; each argument is first replaced by the first
    * value that is not NULL, its own first, so that NULLs are left out as PostgreSQL's `greatest` does (1.1, WP22).
    */
  override protected def extreme(greatest: Boolean, items: Seq[String]): String =
    val firstPresent = items.indices.map(i => (items(i) +: items.patch(i, Nil, 1)).mkString("coalesce(", ", ", ")"))
    firstPresent.mkString(if greatest then "max(" else "min(", ", ", ")")

  /** A localized column is a JSON object (8.2): its keys by `json_each` (1.1, WP22, G6). */
  override protected def localeKeys(q: String): String =
    s"json((select json_group_array(k.key) from (select key from json_each($q) order by key) k))"

  override protected def localeMap(q: String): String = s"json($q)"

  override protected def localeEntries(q: String, alias: String): String = s"json_each($q) $alias"

  /** SQLite has no trigram similarity (1.1, WP22, G9). */
  override protected def similarity(a: String, b: String): String =
    throw new com.anjunar.scalaee.orm.MappingException("similarity is PostgreSQL's pg_trgm; SQLite has no trigram similarity (WP22, G9)")

  // SQLite has no `distinct on`: distinctRoots keeps the first row of each group by row_number() (1.1, D3)
  override protected def nativeDistinctOn: Boolean = false

  // SQLite has no DML in a `with`: the versions first, then the elements, in the session's transaction (1.1, WP15)
  override protected def elementWrite(matched: String, dml: String => String, params: Vector[String | Null]): Vector[Compiled] =
    Vector(elementVersions(matched, params), CountingCompiled(dml(s"($matched) m") + " returning 1", params))

  override protected def sibling(m: EntityMapping): com.anjunar.scalaee.orm.core.SqlQueryCompiler = new SqliteQueryCompiler(m, locales)

  override protected def counted(dml: String, params: Vector[String | Null]): Compiled =
    CountingCompiled(dml + " returning 1", params)

private[orm] object SqliteQueryCompiler:
  /** An instant's text as SQLite's tables keep it (`Sqlite.instant`): nine digits of fraction, `Z`. */
  def instant(v: String): String =
    val i = java.time.Instant.parse(v)
    val s = java.time.Instant.ofEpochSecond(i.getEpochSecond).toString.dropRight(1) // yyyy-MM-ddTHH:mm:ss
    val n = i.getNano.toString
    s + "." + ("0" * (9 - n.length)) + n + "Z"
