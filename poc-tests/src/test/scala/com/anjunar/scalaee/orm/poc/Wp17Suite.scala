package com.anjunar.scalaee.orm.poc

import io.agroal.api.AgroalDataSource
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier
import io.agroal.api.exceptionsorter.PostgreSQLExceptionSorter
import org.postgresql.ds.PGSimpleDataSource

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.spi.ConnectionSource

/** WP17 (A-O10): `JdbcSource` over a `javax.sql.DataSource`, a plain one (`PGSimpleDataSource`, pooled by the source)
  * and a pool (Agroal, as the stack has it, without JTA). Neither sets pgJDBC's `stringtype` or `options`: the source
  * binds parameters as untyped text and sends the plan setting itself.
  */
class Wp17Suite extends LabSuite:

  private def simple(): PGSimpleDataSource =
    val ds = new PGSimpleDataSource
    ds.setURL(url)
    ds

  /** Agroal as the stack would configure it without JTA; `sorted` adds PostgreSQL's exception sorter, without which
    * Agroal keeps a connection the server ended (its `abort` closes the physical connection but does not flush it).
    */
  private def agroal(max: Int, sorted: Boolean = false): AgroalDataSource =
    AgroalDataSource.from(new AgroalDataSourceConfigurationSupplier()
      .connectionPoolConfiguration { cp =>
        val c = cp.maxSize(max).connectionFactoryConfiguration(cf => cf.jdbcUrl(url))
        if sorted then c.exceptionSorter(new PostgreSQLExceptionSorter) else c
      })

  private def one(src: ConnectionSource, text: String, params: String*): String =
    val c = src.lease()
    try c.query(text, params).head.nn finally c.release(false)

  private def pid(src: ConnectionSource): String = one(src, "select pg_backend_pid()::text")

  /** A fixture's order read, changed and saved through `src`: aggregates, untyped parameters, a transaction. */
  private def roundTrip(src: ConnectionSource): Unit =
    val (ids, _) = fixture(1, 2)
    val other    = new Database(src)
    other.session:
      val s = Session.current
      val o = s.get[Order](ids.head)
      assertEquals(o.lines.size, 2)
      o.note.set(Some("from a data source"))
      s.save(o)
    other.session:
      val s = Session.current
      assertEquals(s.query[Order].where(_.note === Some("from a data source")).list.map(_.id.get).contains(ids.head), true)
      s.transaction:
        assertEquals(s.get[Order](ids.head).note.get, Some("from a data source"))

  test("over a plain DataSource: sessions, queries and transactions; connections kept idle here, the generic plan set"):
    val src = JdbcSource.over(simple(), maxIdle = 1)
    try
      roundTrip(src)
      assertEquals(one(src, "show plan_cache_mode"), "force_generic_plan")
      assertEquals(pid(src), pid(src), "one idle connection, reused")
      assertEquals(one(src, "select $1::int + $2::int", "40", "2"), "42", "parameters are untyped text, cast in the statement")
    finally src.close()

  test("over a pool (Agroal, no JTA): each lease borrows, release gives back; the plan set once per physical connection"):
    val pool = agroal(1)
    val src  = JdbcSource.pool(pool)
    try
      roundTrip(src)
      val first = pid(src)
      assertEquals(pid(src), first, "the pool's one connection")
      assertEquals(one(src, "show plan_cache_mode"), "force_generic_plan")
      assertEquals(pool.getMetrics.activeCount, 0L, "every lease went back")
      val held = src.lease()
      held.begin()
      held.query("select 1", Nil)
      held.rollback()
      held.release(false)
      assertEquals(pool.getMetrics.activeCount, 0L)
    finally
      src.close()
      pool.close()

  test("over a pool: a broken connection is aborted and the pool replaces it; a pool's own options are left alone"):
    val pool = agroal(1, sorted = true)
    val src  = JdbcSource.pool(pool)
    try
      val dead = pid(src)
      sql("select pg_terminate_backend($1::int)::text", dead)
      val failed = new Database(src)
      intercept[Throwable](failed.session(Session.current.transaction(Session.current.query[Order].list)))
      val second = pid(src)
      assertNotEquals(second, dead, "the pool opened another connection")
      sql("select pg_terminate_backend($1::int)::text", second)
      intercept[Throwable](failed.session(Session.current.query[Order].list))
      assertNotEquals(pid(src), second, "a statement outside a transaction: discarded too")
      assertEquals(pool.getMetrics.activeCount, 0L)
    finally
      src.close()
      pool.close()
    val plain = JdbcSource.pool(simple(), genericPlans = false)
    try assertEquals(one(plain, "show plan_cache_mode"), "auto", "no setting sent")
    finally plain.close()

  test("the URL source of 1.0 is unchanged: its options carry the plan setting, its idle connections are reused"):
    val src = new JdbcSource(url, maxIdle = 1)
    try
      assertEquals(one(src, "show plan_cache_mode"), "force_generic_plan")
      assertEquals(pid(src), pid(src))
      roundTrip(src)
    finally src.close()
