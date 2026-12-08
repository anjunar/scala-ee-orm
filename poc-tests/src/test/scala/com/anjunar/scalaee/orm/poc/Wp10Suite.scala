package com.anjunar.scalaee.orm.poc

import scala.concurrent.duration.*

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP10 of 1.1 (docs/uow/design.md 2): transactions with options, `RequiresNew`, hooks, the time-out, on PostgreSQL and
  * on SQLite.
  */
abstract class Wp10Suite extends munit.FunSuite:
  protected def open(): (ConnectionSource, Database)
  protected def postgres: Boolean
  private var source: ConnectionSource = null
  protected var db: Database           = null

  override def beforeAll(): Unit =
    val (s, d) = open()
    source = s; db = d
    db.recreateSchema(Reflection.of[Customer])

  override def afterAll(): Unit = source.close()

  private def named(n: String)(using s: Session): Long = s.query[Customer].where(_.name === n).count
  private def customer(n: String)(using s: Session): Customer = { val c = Customer(); c.name.set(n); s.save(c); c }

  test("a read-only transaction reads and refuses writes before any statement"):
    db.session(customer("ro-1"))
    db.session:
      val s = Session.current
      s.transactionWith(TransactionOptions(readOnly = true)):
        assertEquals(named("ro-1"), 1L)
        val before = s.statementCount
        intercept[IllegalStateException](customer("ro-2"))
        intercept[IllegalStateException](s.update[Customer].set(_.name := "x").where(_.name === "ro-1").execute())
        intercept[IllegalStateException](s.deleteWhere[Customer](_.name === "ro-1"))
        assertEquals(s.statementCount, before, "refused before any statement")
        if postgres then
          assertEquals(s.rows(sql"select current_setting('transaction_read_only') as r").head.render, """{"r":"on"}""")
      // the connection is read-write again afterwards (SQLite's query_only is reset)
      s.transactionWith(TransactionOptions())(customer("ro-3"))
      assertEquals(named("ro-3"), 1L)

  test("joining: read-write inside read-only, another isolation level and Mandatory alone are refused"):
    db.session:
      val s = Session.current
      intercept[IllegalStateException](s.transactionWith(TransactionOptions(propagation = Propagation.Mandatory))(()))
      s.transactionWith(TransactionOptions(readOnly = true)):
        intercept[IllegalStateException](s.transactionWith(TransactionOptions())(()))
        s.transactionWith(TransactionOptions(readOnly = true, propagation = Propagation.Mandatory))(())
      s.transactionWith(TransactionOptions(isolation = Some(Isolation.RepeatableRead))):
        if postgres then
          assertEquals(s.rows(sql"select current_setting('transaction_isolation') as i").head.render, """{"i":"repeatable read"}""")
        intercept[IllegalStateException](s.transactionWith(TransactionOptions(isolation = Some(Isolation.Serializable)))(()))
        s.transactionWith(TransactionOptions())(customer("join-1")) // no isolation asked: joins
      assertEquals(named("join-1"), 1L)
      // the 1.0 form joins whatever runs
      s.transactionWith(TransactionOptions(readOnly = true))(s.transaction(assertEquals(named("join-1"), 1L)))

  test("RequiresNew: its own session and transaction, kept when the outer one rolls back"):
    db.session:
      val s = Session.current
      if postgres then
        intercept[IllegalArgumentException]:
          s.transaction:
            customer("outer-1")
            s.transactionWith(TransactionOptions(propagation = Propagation.RequiresNew)) { inner ?=>
              assert(!(Session.current eq s), "a new session")
              customer("inner-1")(using inner)
            }
            throw new IllegalArgumentException("the outer one fails")
        assertEquals((named("outer-1"), named("inner-1")), (0L, 1L))
      else
        // one writer: refused inside a write transaction, allowed inside a read-only one (design 7)
        intercept[IllegalStateException]:
          s.transaction:
            customer("outer-1")
            s.transactionWith(TransactionOptions(propagation = Propagation.RequiresNew))(())
        s.transactionWith(TransactionOptions(readOnly = true)):
          s.transactionWith(TransactionOptions(propagation = Propagation.RequiresNew))(customer("inner-1"))
        assertEquals((named("outer-1"), named("inner-1")), (0L, 1L))

  test("hooks: before commit, after commit, after rollback, after completion, in order"):
    db.session:
      val s   = Session.current
      val log = scala.collection.mutable.ArrayBuffer.empty[String]
      intercept[IllegalStateException](s.afterCommit(log += "outside"))
      s.transaction:
        customer("hook-1")
        s.beforeCommit(log += "before")
        s.afterCommit(log += "committed")
        s.afterRollback(log += "rolled back")
        s.afterCompletion(o => log += s"completed $o")
        s.transaction(s.afterCommit(log += "nested")) // a nested call's hook belongs to the outer transaction
      assertEquals(log.toList, List("before", "committed", "completed Committed", "nested"))
      log.clear()
      intercept[IllegalArgumentException]:
        s.transaction:
          customer("hook-2")
          s.afterRollback(log += "rolled back")
          s.afterCompletion(o => log += s"completed $o")
          throw new IllegalArgumentException("fails")
      assertEquals(log.toList, List("rolled back", "completed RolledBack"))
      assertEquals(named("hook-2"), 0L)
      log.clear()
      val e = intercept[IllegalStateException]:
        s.transaction:
          customer("hook-3")
          s.beforeCommit(throw new IllegalStateException("veto"))
          s.afterRollback(log += "rolled back")
      assertEquals(e.getMessage, "veto")
      assertEquals((log.toList, named("hook-3")), (List("rolled back"), 0L), "a failing beforeCommit rolls back")
      log.clear()
      val f = intercept[IllegalStateException]:
        s.transaction:
          customer("hook-4")
          s.afterCommit(throw new IllegalStateException("first"))
          s.afterCommit(log += "still runs")
          s.afterCommit(throw new IllegalStateException("second"))
      assertEquals((f.getMessage, f.getSuppressed.map(_.getMessage).toList), ("first", List("second")))
      assertEquals((log.toList, named("hook-4")), (List("still runs"), 1L), "the commit stands")

  test("the time-out: checked before each statement and before the commit, then rolled back"):
    db.session:
      val s = Session.current
      intercept[TransactionTimedOut]:
        s.transactionWith(TransactionOptions(timeout = Some(50.millis))):
          customer("late-1")
          Thread.sleep(120)
          customer("late-2")
      intercept[TransactionTimedOut]:
        s.transactionWith(TransactionOptions(timeout = Some(50.millis))):
          customer("late-3")
          Thread.sleep(120)
      assertEquals(named("late-1") + named("late-2") + named("late-3"), 0L)
      // a joined call tightens the deadline
      intercept[TransactionTimedOut]:
        s.transactionWith(TransactionOptions(timeout = Some(10.seconds))):
          s.transactionWith(TransactionOptions(timeout = Some(50.millis)))(Thread.sleep(120))
          customer("late-4")
      s.transactionWith(TransactionOptions(timeout = Some(10.seconds)))(customer("in-time"))
      assertEquals(named("in-time"), 1L)

  test("retrying inside a running transaction is refused"):
    db.session:
      val s = Session.current
      s.transaction(intercept[IllegalStateException](s.retrying(3)(())))

class Wp10PostgresSuite extends Wp10Suite:
  protected def postgres = true
  protected def open() =
    val server = sys.env.getOrElse("SCALA_EE_ORM_SERVER", "jdbc:postgresql://127.0.0.1:54329/")
    val admin  = new JdbcSource(server + "postgres?user=postgres")
    val c      = admin.lease()
    if c.query("select datname from pg_database where datname = 'orm_wp10'", Nil).isEmpty then c.query("create database orm_wp10", Nil)
    c.release(false)
    admin.close()
    val s = new JdbcSource(server + "orm_wp10?user=postgres")
    (s, new Database(s))

class Wp10SqliteSuite extends Wp10Suite:
  protected def postgres = false
  protected def open() =
    val dir = java.nio.file.Paths.get("target", "sqlite")
    java.nio.file.Files.createDirectories(dir)
    val file = dir.resolve("orm_wp10.db")
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val s = SqliteJdbcSource.file(file)
    (s, new Database(s, dialect = Sqlite.dialect))
