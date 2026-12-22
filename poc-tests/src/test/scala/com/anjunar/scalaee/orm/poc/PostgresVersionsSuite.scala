package com.anjunar.scalaee.orm.poc

import scala.concurrent.duration.*

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.spi.{Dialect, PostgresVersion, SqlFailure}

/** What depends on the server's version (docs/pg15/report.md): the oldest one supported, the save's assertion and the
  * time-out of a transaction. CI runs it, as every suite, on each version from `PostgresVersion.Minimum` to 19.
  */
class PostgresVersionsSuite extends LabSuite:

  test("the server's version, with and without a statement; an older server is refused by name"):
    val c = source.lease()
    try
      val asked = PostgresVersion.major(c.query("show server_version_num", Nil).head.nn)
      assertEquals(c.serverVersion, asked)
      assert(asked >= PostgresVersion.Minimum)
    finally c.release(false)
    PostgresVersion.check(PostgresVersion.Minimum)
    val e = intercept[SqlFailure](PostgresVersion.check(PostgresVersion.major("140013")))
    assertEquals((e.sqlState, e.getMessage), ("0A000", "Scala EE ORM needs PostgreSQL 15 or later; this server is PostgreSQL 14"))

  test("the statements of a time-out: the version is asked only where one is set"):
    def begin(o: TransactionOptions, server: => Int) = Dialect.postgresql.begin(o, server)
    assertEquals(begin(TransactionOptions(readOnly = true), fail("asked")), Vector("set transaction read only"))
    val limit = TransactionOptions(timeout = Some(2.seconds))
    assertEquals(begin(limit, 17), Vector("set local transaction_timeout = '2000ms'"))
    assertEquals(begin(limit, 19), Dialect.postgresql.begin(limit))
    assert(begin(limit, 16).head.contains("statement_timeout"))

  test("a transaction's limits as the server has them: a stricter one of the application stays, all end with the transaction"):
    val names = Seq("statement_timeout", "idle_in_transaction_session_timeout")
    /** The limits inside a transaction of two seconds, and after it, on a connection that starts with `own`. */
    def limits(own: String): (Seq[String], Seq[String]) =
      val p = new java.util.Properties
      p.put("options", s"-c plan_cache_mode=force_generic_plan -c statement_timeout=$own")
      val one = new JdbcSource(url, p, maxIdle = 1)
      def read()(using Session): Seq[String] =
        names.map(n => Session.current.rows(sql"select current_setting($n) as t".from[Product]).head.fields.head._2 match
          case Json.Str(v) => v
          case other       => fail(s"$n: $other"))
      try new Database(one).session:
        val inside = Session.current.transactionWith(TransactionOptions(timeout = Some(2.seconds)))(read())
        (inside, read())
      finally one.close()
    val c      = source.lease()
    val server = try c.serverVersion finally c.release(false)
    // from 17 on, transaction_timeout alone
    val (none, strict, loose) = if server >= 17 then (Seq("0", "0"), Seq("100ms", "0"), Seq("1min", "0"))
      else (Seq("2s", "2s"), Seq("100ms", "2s"), Seq("2s", "2s"))
    assertEquals(limits("0"), (none, Seq("0", "0")))
    assertEquals(limits("100ms"), (strict, Seq("100ms", "0")))
    assertEquals(limits("60s"), (loose, Seq("1min", "0")))

  test("a statement that runs past the transaction's time-out is ended by the server, and nothing of it stays"):
    db.session:
      val s  = Session.current
      val t0 = System.nanoTime()
      intercept[DatabaseError]:
        s.transactionWith(TransactionOptions(timeout = Some(300.millis))):
          val c = Customer(); c.name.set("too-late"); s.save(c)
          s.rows(sql"select pg_sleep(20)::text as t".from[Product])
      assert((System.nanoTime() - t0).nanos < 10.seconds, "the server ended the statement")
      assert(!s.inTransaction)
      assertEquals(sql("select count(*)::text from customer where name = 'too-late'").head, "0")
      // the source gives a usable connection afterwards, without the limits
      s.transaction { val c = Customer(); c.name.set("after"); s.save(c) }
      assertEquals(sql("select count(*)::text from customer where name = 'after'").head, "1")
