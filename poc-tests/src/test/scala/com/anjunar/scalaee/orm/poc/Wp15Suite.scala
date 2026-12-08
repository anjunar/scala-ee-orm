package com.anjunar.scalaee.orm.poc

import java.util.UUID
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, Executors, TimeUnit}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP15 (docs/wp15/report.md): locking queries (`forUpdate`, `skipLocked`, `noWait`, `lockTimeout`) and locking loads
  * (`get` and `find` with a `LockWait`), on PostgreSQL with concurrent workers, and SQLite's semantics.
  */
class Wp15Suite extends LabSuite:

  private val roots = Seq(Reflection.of[W15Job])

  private def thread(body: => Any): Thread = new Thread(() => { body; () })

  private def jobs(on: Database, n: Int): Vector[UUID] =
    on.recreateSchema(roots*)
    on.session:
      (1 to n).toVector.map { i =>
        val j = W15Job(); j.name.set(s"job $i"); j.priority.set(i % 5); j.steps.add({ val s = W15Step(); s.label.set("s0"); s })
        Session.current.save(j); j.id.get
      }

  private def next(using s: Session): Query[W15Job] =
    s.query[W15Job].where(_.ready === true).orderBy(_.priority.asc).limit(1)

  /** Workers in threads, each taking the next ready job in a transaction of its own until none is left. */
  private def work(on: Database, workers: Int, take: Query[W15Job] => Query[W15Job], hold: Long): Vector[(String, UUID)] =
    val taken = new ConcurrentLinkedQueue[(String, UUID)]()
    val pool  = Executors.newFixedThreadPool(workers)
    val start = new CountDownLatch(1)
    for w <- 1 to workers do
      pool.submit((() => {
        start.await()
        var more = true
        while more do
          on.session:
            val s = Session.current
            s.transaction:
              take(next(using s)).list.headOption match
                case None => more = false
                case Some(j) =>
                  j.ready.set(false); j.takenBy.set(s"w$w"); s.save(j)
                  taken.add((s"w$w", j.id.get))
                  if hold > 0 then Thread.sleep(hold)
      }): Runnable)
    start.countDown()
    pool.shutdown()
    assert(pool.awaitTermination(60, TimeUnit.SECONDS))
    taken.asScala.toVector

  test("refused outside a transaction, in a read-only transaction and in a read-only session"):
    val id = jobs(db, 1).head
    db.session:
      val s = Session.current
      assert(intercept[IllegalStateException](next.forUpdate.list).getMessage.contains("needs a transaction"))
      assert(intercept[IllegalStateException](s.get[W15Job](id, LockWait.Wait)).getMessage.contains("needs a transaction"))
      s.transactionWith(TransactionOptions(readOnly = true)):
        assert(intercept[IllegalStateException](next.skipLocked.list).getMessage.contains("read-only transaction"))
    val ro = db.openSession(readOnly = true)
    try ro.transaction(assert(intercept[IllegalStateException](ro.find[W15Job](id, LockWait.Wait)).getMessage.contains("read-only session")))
    finally ro.close()
    db.session:
      val s = Session.current
      s.transaction:
        assert(intercept[UnsupportedOperationException](next.forUpdate.count).getMessage.contains("count of a locking query"))
        assert(intercept[IllegalArgumentException](s.get[W15Job](id, LockWait.SkipLocked)).getMessage.contains("find(id, LockWait.SkipLocked)"))

  test("the statement: the root row only, with where, order and limit; the wait clause"):
    db.session:
      val s = Session.current
      assertEquals(next.skipLocked.compiled.sql.replaceAll("\\$\\d+", "?"),
        "select r.\"id\"::text || ':' || r.\"version\"::text from \"wp15_job\" r where r.\"ready\" = ?::bool order by r.\"priority\" asc limit 1 for no key update of r skip locked")
      assert(next.noWait.compiled.sql.endsWith("for no key update of r nowait"))
      assert(next.forUpdate.compiled.sql.endsWith("for no key update of r"))

  test("PostgreSQL: four workers with skipLocked never take the same job, and take all of them"):
    val ids   = jobs(db, 40)
    val taken = work(db, 4, _.skipLocked, hold = 5)
    assertEquals(taken.map(_._2).distinct.size, taken.size, "no job twice")
    assertEquals(taken.map(_._2).toSet, ids.toSet, "every job")
    assert(taken.map(_._1).distinct.size > 1, s"the work was shared: ${taken.groupBy(_._1).view.mapValues(_.size).toMap}")

  test("PostgreSQL: workers with forUpdate wait for each other and never take the same job either"):
    val ids   = jobs(db, 12)
    val taken = work(db, 3, _.forUpdate, hold = 5)
    assertEquals(taken.map(_._2).distinct.size, taken.size, "no job twice")
    // after the wait PostgreSQL re-checks the locked row: the holder took it, so the waiter's scan goes on to the next
    // ready job, and no worker stops early (docs/wp15/report.md)
    assertEquals(taken.map(_._2).toSet, ids.toSet, "every job")

  test("PostgreSQL: without skipLocked, forUpdate waits, and the waiter reads the holder's committed aggregate"):
    val id      = jobs(db, 1).head
    val locked  = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val holder = thread(db.session {
      val s = Session.current
      s.transaction:
        val j = s.get[W15Job](id, LockWait.Wait)
        locked.countDown()
        release.await()
        j.name.set("changed"); j.steps.add({ val x = W15Step(); x.label.set("s1"); x }); s.save(j)
    })
    holder.start()
    locked.await()
    val t0 = System.nanoTime()
    thread { Thread.sleep(300); release.countDown() }.start()
    val (name, steps, version) = db.session:
      val s = Session.current
      s.transaction:
        val j = s.query[W15Job].where(_.id === id).forUpdate.one
        (j.name.get, j.steps.snapshot.map(_.label.get), j.version.get)
    holder.join()
    assert((System.nanoTime() - t0) / 1000000 >= 250, "it waited for the holder")
    assertEquals((name, steps, version), ("changed", Vector("s0", "s1"), 1L), "root and children after the wait (4.5, E-O3)")

  test("PostgreSQL: noWait and a lock time-out fail with LockNotAvailable; skipLocked and find skip; the time-out is restored"):
    val id      = jobs(db, 2).head
    val locked  = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val holder = thread(db.session {
      val s = Session.current
      s.transaction:
        s.get[W15Job](id, LockWait.Wait)
        locked.countDown()
        release.await()
    })
    holder.start()
    locked.await()
    try
      def inTx[A](body: Session => A): A = db.session(Session.current.transaction(body(Session.current)))
      intercept[LockNotAvailable](inTx(s => s.query[W15Job].where(_.id === id).noWait.list))
      intercept[LockNotAvailable](inTx(s => s.get[W15Job](id, LockWait.NoWait)))
      val t0 = System.nanoTime()
      intercept[LockNotAvailable](inTx(s => s.query[W15Job].where(_.id === id).lockTimeout(200.millis).list))
      val waited = (System.nanoTime() - t0) / 1000000
      assert(waited >= 180 && waited < 5000, s"waited $waited ms")
      assertEquals(inTx(s => s.find[W15Job](id, LockWait.SkipLocked)), None)
      assertEquals(inTx(s => s.query[W15Job].orderBy(_.name.asc).skipLocked.list.map(_.id.get)).contains(id), false)
      // a time-out that is not reached leaves the transaction's setting as it was
      def setting(s: Session) = s.rows(sql"select current_setting('lock_timeout') as t".from[W15Job]).map(_.toString)
      val before = inTx(setting)
      assertEquals(inTx { s => s.query[W15Job].where(_.id =!= id).lockTimeout(1.second).list.size; setting(s) }, before)
    finally
      release.countDown()
      holder.join()

  test("a held copy older than the locked row is StaleAggregate"):
    val id = jobs(db, 1).head
    db.session:
      val s = Session.current
      s.get[W15Job](id).name.get
      db.session { val o = Session.current; val j = o.get[W15Job](id); j.name.set("other"); o.save(j) }
      s.transaction(intercept[StaleAggregate](s.get[W15Job](id, LockWait.Wait)))
      s.transaction(intercept[StaleAggregate](s.query[W15Job].where(_.id === id).forUpdate.list))

  private def liteFile(n: String) =
    val file = java.nio.file.Paths.get("target", "sqlite", n)
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    SqliteJdbcSource.file(file)

  test("SQLite: the write transaction is the lock; every mode answers the rows, workers never take a job twice"):
    val lite = liteFile("orm_wp15.db")
    try
      val on  = new Database(lite, dialect = Sqlite.dialect)
      val ids = jobs(on, 20)
      on.session:
        val s = Session.current
        assert(!next.skipLocked.compiled.sql.contains("for "), "no lock clause")
        s.transaction:
          for q <- Seq(next.forUpdate, next.skipLocked, next.noWait, next.lockTimeout(100.millis)) do
            assertEquals(q.list.size, 1)
          assertEquals(s.find[W15Job](ids.head, LockWait.SkipLocked).map(_.id.get), Some(ids.head))
      val taken = work(on, 3, _.skipLocked, hold = 2)
      assertEquals(taken.map(_._2).distinct.size, taken.size, "no job twice")
      assertEquals(taken.map(_._2).toSet, ids.toSet)
    finally lite.close()