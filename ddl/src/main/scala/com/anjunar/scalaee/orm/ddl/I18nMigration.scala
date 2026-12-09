package com.anjunar.scalaee.orm.ddl

import com.anjunar.scalaee.orm.core.Mapping.quote

/** Recipes that move an application's translations into the ORM's localized columns (1.1, WP2 step 7, D-I5): DDL
  * manager hooks, run once, at the revision where the application moves to the ORM. Not a run-time mode.
  */
object I18nMigration:

  /** The hook that folds `hibernate-i18n`'s translation rows into the ORM's localized columns of `table`.
    *
    * `hibernate-i18n` keeps a class's translated fields in `<table>_translation`: one row per entity and locale, keyed by
    * `page_id` (the entity's id) and `locale`, a text column per translated field, `row_version` and, for a tenant's
    * entities, the tenant's column. The ORM keeps each localized member in a column of its own table, every language
    * in one JSON object (D-I1). The hook sets each of `columns` (the translation table's column to the ORM's column of
    * `table`) to the object of its non-null values by locale; a row without any keeps the column's value.
    *
    * Run it in the revision whose model adds the localized members: the revision before is the model of the schema as
    * Hibernate left it (adopted, `adoptExisting`). A localized member that is not optional is a `not null` column and
    * needs a backfill for the rows that exist ([[emptyObjects]]); the hook then refuses, and the migration rolls back,
    * where a row of such a member has no value in any locale (make it optional, or give it values first). The
    * translation table may be dropped in the same revision (since WP18 a revision with hooks drops after them), or in a
    * later one once the move is checked.
    *
    * @param id               the hook's id in the history
    * @param table            the ORM's table
    * @param columns          the translation table's column and the ORM's localized column it fills
    * @param translationTable `<table>_translation` where empty
    * @param idColumn         the ORM table's id column `page_id` refers to
    * @param tenant           the translation table's tenant column and the ORM table's, where entities are a tenant's
    */
  def fromHibernateI18n(id: String, table: String, columns: Seq[(String, String)], translationTable: String = "",
      idColumn: String = "id", tenant: Option[(String, String)] = None): Hook =
    require(columns.nonEmpty, "no columns to fold")
    val source = if translationTable.isEmpty then table + "_translation" else translationTable
    val text   = s"hibernate-i18n $source -> $table (${columns.map((a, b) => s"$a=$b").mkString(", ")}) by $idColumn" +
      tenant.fold("")((a, b) => s" tenant $a=$b")
    Hook(id, Sha256.hex(text), ctx => run(ctx, table, columns, source, idColumn, tenant))

  /** Backfills that give the existing rows of `columns` (localized members that are not optional, new in this
    * revision) an empty object, for [[fromHibernateI18n]] to fill.
    */
  def emptyObjects(id: String, table: String, columns: String*): Seq[Backfill] =
    columns.map(c => Backfill(s"$id:$c", table, c, Fill.text("{}")))

  private def run(ctx: HookContext, table: String, columns: Seq[(String, String)], source: String, idColumn: String,
      tenant: Option[(String, String)]): Unit =
    val postgres = ctx.dialect == "postgresql"
    val agg      = if postgres then "jsonb_object_agg" else "json_group_object"
    val sets = columns.map { (from, to) =>
      val q = "tr." + quote(from)
      val where = s"tr.${quote("page_id")} = t.${quote(idColumn)} and $q is not null" +
        tenant.fold("")((a, b) => s" and tr.${quote(a)} = t.${quote(b)}")
      s"${quote(to)} = coalesce((select $agg(tr.${quote("locale")}, $q) from ${quote(source)} as tr where $where), t.${quote(to)})"
    }
    ctx.execute(s"update ${quote(table)} as t set ${sets.mkString(", ")}")
    val required = ctx.target.table(table).toVector.flatMap(_.columns).filterNot(_.nullable).map(_.name).toSet
    for (_, to) <- columns if required(to) do
      val empty = if postgres then s"${quote(to)} = '{}'::jsonb" else s"json(${quote(to)}) = '{}'"
      val n = ctx.execute(s"select count(*) from ${quote(table)} where $empty").headOption.fold("0")(v => String.valueOf(v))
      if n != "0" then
        throw new IllegalStateException(
          s"$table.$to is required, but $n rows have no value in any locale in $source; make the member optional or give them values first")
