package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.Statements
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** `rows(sql"…".from[T])` in a tenant's session: the tenant's filtering CTEs are inlined, so a fragment that names the
  * table twice (a self-join, a correlated `not exists`) uses the period index; on PostgreSQL by EXPLAIN, on SQLite by
  * EXPLAIN QUERY PLAN.
  */
class FC412Suite extends LabSuite:

  private val ta = SessionScope(tenant = Some("ta"))

  /** A self-join: a visit and the visitor's later one within the period. */
  private def selfJoin = sql"""select a.id || '|' || b.id as k from fc412_visit a join fc412_visit b
    on b.visitor = a.visitor and b.started_at > a.started_at
    where a.started_at between 5000 and 5100 and b.started_at between 5000 and 5100""".from[Fc412Visit]
  /** A correlated `not exists`: the period's first visit of each visitor. */
  private def firstVisits = sql"""select a.id || '' as k from fc412_visit a where a.started_at between 5000 and 5100
    and not exists (select 1 from fc412_visit x where x.visitor = a.visitor and x.started_at < a.started_at
    and x.started_at between 5000 and 5100)""".from[Fc412Visit]

  /** The same queries without CTEs, the tenant in their text. */
  private val plain = Vector(
    """select a.id || '|' || b.id from fc412_visit a join fc412_visit b on b.visitor = a.visitor and
      |b.started_at > a.started_at and b.tenant = a.tenant where a.tenant = 'ta' and a.started_at between 5000 and 5100
      |and b.started_at between 5000 and 5100""".stripMargin,
    """select a.id || '' from fc412_visit a where a.tenant = 'ta' and a.started_at between 5000 and 5100 and not exists
      |(select 1 from fc412_visit x where x.tenant = 'ta' and x.visitor = a.visitor and x.started_at < a.started_at and
      |x.started_at between 5000 and 5100)""".stripMargin)

  private def fill(on: Database): Unit =
    on.recreateSchema(Reflection.of[Fc412Visit])
    for t <- Seq("ta", "tb") do on.sessionIn(SessionScope(tenant = Some(t))):
      val s  = Session.current
      val vs = (0 until 10000).map { i => val v = Fc412Visit(); v.visitor.set(s"v${i % 40}"); v.startedAt.set(i.toLong); v }
      vs.grouped(500).foreach(g => s.saveAll(g))

  private def keys(rows: Vector[Json.Obj]): Vector[String] =
    rows.map(_.fields.collectFirst { case ("k", Json.Str(k)) => k }.get).sorted

  private def check(on: Database, raw: String => Vector[String], explain: String => String, hint: String): Unit =
    on.sessionIn(ta):
      val s = Session.current
      for (d, q) <- Seq(selfJoin, firstVisits).zip(plain) do
        val (text, params) = s.declaredText(d)
        assert(params.isEmpty)
        assert(text.contains(s""""fc412_visit" $hint (select * from """), text)
        val plan = explain(text.replace(Statements.Tenant, "'ta'"))
        assert(!plan.contains("CTE") && !plan.contains("MATERIALIZE"), plan)
        assert(plan.contains("fc412_visit_started_at_idx"), plan)
        val got = keys(s.rows(d))
        assert(got.nonEmpty)
        assertEquals(got, raw(q).sorted, "the results of the same query with the tenant in its text")

  test("PostgreSQL: a self-join and a correlated not exists over a tenant table read the period index, no CTE scan"):
    fill(db)
    sql("analyze fc412_visit")
    check(db, q => sql(q).map(_.nn), t => sql("explain " + t).map(_.nn).mkString("\n"), "as not materialized")
    // without the hint PostgreSQL materializes the filter the fragment names twice and scans it
    db.sessionIn(ta):
      val text = Session.current.declaredText(selfJoin)._1.replace(Statements.Tenant, "'ta'").replace(" as not materialized (", " as (")
      assert(sql("explain " + text).map(_.nn).mkString("\n").contains("CTE Scan"))
    // the writing CTEs of a save and a bulk update take no hint
    for m <- Seq(db.mappingOf(Reflection.of[Fc412Visit]), db.mappingOf(Reflection.of[Order])); st = db.statements(m)
        text <- Seq(st.insert, st.update, st.delete) do
      assert(!text.contains("materialized"), text)

  test("SQLite: the same"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_fc412.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try
      val on = new Database(lite, dialect = Sqlite.dialect)
      fill(on)
      val jdbc = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath)
      try
        jdbc.createStatement().execute("analyze")
        def query(q: String, col: Int): Vector[String] =
          val rs = jdbc.createStatement().executeQuery(q)
          val b  = Vector.newBuilder[String]
          while rs.next() do b += rs.getString(col)
          b.result()
        val version = query("select sqlite_version()", 1).head
        def explain(t: String) = query("explain query plan " + t, 4).mkString("\n")
        // what each form does on this SQLite
        on.sessionIn(ta):
          val (text, _) = Session.current.declaredText(selfJoin)
          val lit = text.replace(Statements.Tenant, "'ta'")
          println(s"[fc412] SQLite $version, the CTE as the dialect writes it:\n${explain(lit)}")
          println(s"[fc412] with as not materialized:\n${explain(lit.replace("\" as (", "\" as not materialized ("))}")
          println(s"[fc412] with as materialized:\n${explain(lit.replace("\" as (", "\" as materialized ("))}")
        check(on, q => query(q, 1), explain, Sqlite.dialect.filterCte)
      finally jdbc.close()
    finally lite.close()
