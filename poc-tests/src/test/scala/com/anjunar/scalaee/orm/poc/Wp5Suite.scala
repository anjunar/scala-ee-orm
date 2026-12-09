package com.anjunar.scalaee.orm.poc

import scala.collection.mutable

import com.anjunar.scalaee.http.spi.{Suspension, SuspensionInterceptor}
import com.anjunar.scalaee.orm.rs.{OrmRest, OrmUnitOfWork}
import com.anjunar.scalaee.orm.servlet.OrmFilter
import com.anjunar.scalaee.orm.spi.{WaitInterceptor, Waits}

/** WP5 (P4-F1): a wait of a connection source runs inside `spi.Waits`' interceptors; the servlet filter makes it one of
  * Servlet's suspensions. The suspension itself is G2's (conformanceCheck, the `wasm` row).
  */
class Wp5Suite extends munit.FunSuite:

  test("Waits: the interceptors around a wait, the first added outermost, each once"):
    val trace = mutable.ArrayBuffer.empty[String]
    def named(n: String) = new WaitInterceptor:
      def around[T](waiting: () => T): T = { trace += s"$n in"; try waiting() finally trace += s"$n out" }
    val (a, b) = (named("a"), named("b"))
    Waits.add(a); Waits.add(b); Waits.add(a)
    try assertEquals(Waits.run(() => { trace += "wait"; 7 }), 7)
    finally { Waits.remove(a); Waits.remove(b) }
    assertEquals(trace.toVector, Vector("a in", "b in", "wait", "b out", "a out"))
    assertEquals(Waits.run(() => 1), 1)

  test("the servlet filter registers Servlet's Suspension: Servlet's interceptors run around a wait"):
    new OrmFilter(null)
    val seen = mutable.ArrayBuffer.empty[String]
    val i    = new SuspensionInterceptor:
      def around[T](suspend: () => T): T = { seen += "servlet"; suspend() }
    Suspension.addInterceptor(i)
    val before = Suspension.suspensions
    try assertEquals(Waits.run(() => "x"), "x")
    finally
      Suspension.removeInterceptor(i)
      Waits.remove(OrmFilter.suspension)
    assertEquals((seen.toVector, Suspension.suspensions - before), (Vector("servlet"), 1L))

  test("one registration per key: the filter, the REST provider and the application register Servlet's suspension; a wait suspends once"):
    new OrmFilter(null)
    OrmUnitOfWork(null, _ => com.anjunar.scalaee.orm.SessionScope())
    Waits.add(OrmFilter.suspension)
    Waits.add(OrmRest.suspension)
    val before = Suspension.suspensions
    try
      assertEquals(Waits.size, 1)
      Waits.run(() => ())
      assertEquals(Suspension.suspensions - before, 1L)
    finally Waits.remove(OrmRest.suspension)
    assertEquals(Waits.size, 0, "removed by its key")
