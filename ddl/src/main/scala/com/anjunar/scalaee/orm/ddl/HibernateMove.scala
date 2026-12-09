package com.anjunar.scalaee.orm.ddl

import com.anjunar.scalaee.orm.core.Mapping.quote

/** Recipes for an application's move from a Hibernate schema to the ORM's (1.1, WP18, A-O6): DDL manager hooks, run
  * once, in the revision where the application's model becomes the ORM's. The revision before is the schema as
  * Hibernate left it, recorded by [[DdlManager.adoptLive]]. PostgreSQL only. Each hook declares what it fills or
  * converts, so the revision's DDL is split around it ([[Hook]]): it reads the columns the revision drops and writes
  * the ones it adds; a check that fails rolls the whole migration back.
  *
  * What needs no recipe: a `LocalDateTime` column stays `timestamp` (D-S2) and an `Instant` one `timestamptz`, as
  * Hibernate wrote them; a discriminator `varchar(31)` becomes `text` (a widening); the keys led by the tenant and the
  * owner keys named on the collection (`@Column`, F-UP8) are constraints and names the planner changes. Translations
  * are [[I18nMigration.fromHibernateI18n]].
  */
object HibernateMove:

  private def count(ctx: HookContext, sql: String): Long = ctx.execute(sql).headOption.flatMap(Option(_)).fold(0L)(_.toLong)

  /** An owned to-one whose key moves from the owner to the owned table (F-UP15): Hibernate's `User.info_id` becomes
    * `UserInfo.user_id`. The hook sets `child.childColumn` to the id of the owner row whose `ownerColumn` names the
    * child. It refuses, and the migration rolls back, where two owners name one child, or where the new key is
    * required and a child has no owner (an orphan Hibernate left: delete it first).
    */
  def ownedToOne(id: String, owner: String, ownerColumn: String, child: String, childColumn: String,
      ownerId: String = "id", childId: String = "id"): Hook =
    val text = s"owned to-one $owner.$ownerColumn -> $child.$childColumn ($ownerId, $childId)"
    Hook(id, Sha256.hex(text), ctx =>
      val (o, oc, ch, cc) = (quote(owner), quote(ownerColumn), quote(child), quote(childColumn))
      val shared = count(ctx, s"select count(*) from (select $oc from $o where $oc is not null group by $oc having count(*) > 1) as x")
      if shared > 0 then
        throw new IllegalStateException(s"$owner.$ownerColumn: $shared rows of $child are named by more than one owner; an owned to-one has one")
      ctx.execute(s"update $ch as c set $cc = o.${quote(ownerId)} from $o as o where o.$oc = c.${quote(childId)}")
      val required = ctx.target.table(child).flatMap(_.columns.find(_.name == childColumn)).exists(!_.nullable)
      if required then
        val orphans = count(ctx, s"select count(*) from $ch where $cc is null")
        if orphans > 0 then
          throw new IllegalStateException(s"$child.$childColumn is required, but $orphans rows of $child have no owner in $owner.$ownerColumn; delete them first")
    , fills = Seq(child -> childColumn))

  /** A link table's tenant column, new in the ORM's schema (A-O1), from its owner's row. Required: a link row whose
    * owner is missing refuses the migration.
    */
  def linkTenant(id: String, link: String, ownerColumn: String, owner: String, tenantColumn: String = "tenant",
      ownerTenant: String = "tenant", ownerId: String = "id"): Hook =
    val text = s"link tenant $link.$tenantColumn <- $owner.$ownerTenant by $link.$ownerColumn = $owner.$ownerId"
    Hook(id, Sha256.hex(text), ctx =>
      val (l, tc) = (quote(link), quote(tenantColumn))
      ctx.execute(s"update $l as l set $tc = o.${quote(ownerTenant)} from ${quote(owner)} as o where o.${quote(ownerId)} = l.${quote(ownerColumn)}")
      val required = ctx.target.table(link).flatMap(_.columns.find(_.name == tenantColumn)).exists(!_.nullable)
      if required then
        val missing = count(ctx, s"select count(*) from $l where $tc is null")
        if missing > 0 then throw new IllegalStateException(s"$link.$tenantColumn: $missing rows have no owner in $owner")
    , fills = Seq(link -> tenantColumn))

  /** Large objects to `bytea` (F-C4-1): JPA's `@Lob Array[Byte]` keeps the bytes in `pg_largeobject` and an `oid` in the
    * column; the ORM keeps them in the row. For each column the hook copies `lo_get` of the old column into the new
    * `bytea` one and checks every row, length and SHA-256 of the copy against the large object; a difference rolls
    * the migration back. Then, with `unlink`, it unlinks the objects (each once, also where rows share one), which needs
    * the approval `unlink:<table>.<column>`; without, they stay for `vacuumlo`. The old columns are dropped after the
    * hooks.
    */
  def largeObjects(id: String, table: String, columns: Seq[String], unlink: Boolean = true): Hook =
    require(columns.nonEmpty, "no columns")
    val text = s"large objects $table (${columns.mkString(", ")}) to bytea, unlink $unlink"
    Hook(id, Sha256.hex(text), ctx =>
      val t = quote(table)
      for col <- columns do
        val (c, old) = (quote(col), quote(ctx.convertedFrom(table, col)))
        ctx.execute(s"update $t set $c = lo_get($old) where $old is not null")
        val bad = count(ctx, s"select count(*) from $t where $old is not null and ($c is null or " +
          s"octet_length($c) <> octet_length(lo_get($old)) or sha256($c) <> sha256(lo_get($old)))")
        if bad > 0 then throw new IllegalStateException(s"$table.$col: $bad rows differ from their large objects after the copy")
        if unlink then
          ctx.execute(s"select lo_unlink(o) from (select distinct $old as o from $t where $old is not null) as x " +
            "where exists (select 1 from pg_largeobject_metadata as m where m.oid = x.o)")
    , converts = columns.map(table -> _), approvals = if unlink then columns.map(c => s"unlink:$table.$c") else Nil)