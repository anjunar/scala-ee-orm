package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP15's query-language gaps (docs/wp15/report.md, D-S5, F-UP9, F-UP14): `trim`, `length`, `concat`, `coalesce`,
  * `cast`, `case`, a value array's `holds` and `cardinality`, typed `having`, `Fragment ++`; on PostgreSQL and SQLite.
  */
class Wp15QuerySuite extends LabSuite:

  private def fill(d: Database): Unit =
    d.recreateSchema(Reflection.of[W15QItem])
    d.session:
      val s = Session.current
      def item(name: String, note: Option[String], qty: Int, tags: Seq[String], scores: Seq[Int]) =
        val i = W15QItem(); i.name.set(name); i.note.set(note); i.qty.set(qty); i.amount.set(BigDecimal(qty) / 4)
        tags.foreach(i.tags.add); scores.foreach(i.scores.add)
        s.save(i)
      item("  apple ", Some("red"), 3, Seq("fruit", "red"), Seq(1, 2))
      item("banana", None, 7, Seq("fruit"), Seq(5))
      item("carrot", Some("long"), 9, Nil, Nil)
      item("banana", Some("ripe"), 2, Seq("fruit", "yellow"), Seq(2, 2, 3))

  private def checks(d: Database): Unit =
    fill(d)
    d.session:
      val s = Session.current
      def names(q: Query[W15QItem]) = q.orderBy(_.qty.asc).list.map(_.name.get.trim)
      // trim, length, concat, lower
      assertEquals(names(s.query[W15QItem].where(i => trim(i.name.col) === "apple")), Vector("apple"))
      assertEquals(names(s.query[W15QItem].where(i => length(trim(i.name.col)) === 6)), Vector("banana", "banana", "carrot"))
      assertEquals(s.query[W15QItem].select(i => concat(trim(i.name.col), "-", lower(coalesce(i.note.col, "none")))).orderBy(_.qty.asc).list,
        Vector("banana-ripe", "apple-red", "banana-none", "carrot-long"))
      // coalesce, cast, case
      assertEquals(s.query[W15QItem].select(i => coalesce(i.note.col, "none")).orderBy(_.qty.asc).list, Vector("ripe", "red", "none", "long"))
      assertEquals(s.query[W15QItem].select(i => cast[String](i.qty.col, "text")).orderBy(_.qty.asc).list, Vector("2", "3", "7", "9"))
      assertEquals(s.query[W15QItem].select(i => when(i.qty > 5, "big").when(i.qty > 2, "mid").otherwise("small")).orderBy(_.qty.asc).list,
        Vector("small", "mid", "big", "big"))
      assertEquals(names(s.query[W15QItem].where(i => when(i.note.isEmpty, 0).otherwise(i.qty.col) > 2)), Vector("apple", "carrot"))
      // a value array: holds, cardinality
      assertEquals(names(s.query[W15QItem].where(_.tags.holds("fruit"))), Vector("banana", "apple", "banana"))
      assertEquals(names(s.query[W15QItem].where(i => i.tags.holds("red") || i.scores.holds(5))), Vector("apple", "banana"))
      assertEquals(names(s.query[W15QItem].where(_.tags.cardinality === 0)), Vector("carrot"))
      assertEquals(s.query[W15QItem].select(_.scores.cardinality).orderBy(_.qty.asc).list, Vector(3, 2, 1, 0))
      // typed having
      assertEquals(s.query[W15QItem].select(i => tuple(i.name.col, count)).groupBy(_.name.col).having(_ => count > 1L).list,
        Vector(("banana", 2L)))
      assertEquals(s.query[W15QItem].select(i => tuple(i.name.col, sum(i.qty.col))).groupBy(_.name.col)
        .having(i => sum(i.qty.col) >= BigDecimal(9)).orderBy(_.name.asc).list.map(_._1), Vector("banana", "carrot"))

  test("functions, value arrays and having on PostgreSQL"):
    checks(db)

  test("the same on SQLite"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp15q.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try checks(new Database(lite, dialect = Sqlite.dialect))
    finally lite.close()

  test("Fragment ++ and join: a condition added on a branch (F-UP14)"):
    val base = sql"select name from wp15q_item where qty > ${1}"
    def query(extra: Option[String]) = extra.fold(base)(n => base ++ sql" and name = ${n}") ++ sql" order by qty"
    assertEquals(query(Some("carrot")), Fragment(Seq("select name from wp15q_item where qty > ", " and name = ", " order by qty"), Seq(1, "carrot")))
    assertEquals(query(None).parts, Seq("select name from wp15q_item where qty > ", " order by qty"))
    assertEquals(Fragment.join(Seq(sql"a = ${1}", sql"b = ${2}", sql"c"), " and "),
      Fragment(Seq("a = ", " and b = ", " and c"), Seq(1, 2)))
    assertEquals(Fragment.join(Nil, " and "), Fragment.empty)
    fill(db)
    db.session:
      assertEquals(Session.current.rows(query(Some("carrot")).from[W15QItem]).size, 1)
      assertEquals(Session.current.rows(query(None).from[W15QItem]).size, 4)

  /** D-S5's rest: bulk updates from expressions, arithmetic, subqueries on another root, paths by name, native DML. */
  private def more(d: Database): Unit =
    fill(d)
    d.session:
      val s = Session.current
      def names(q: Query[W15QItem]) = q.orderBy(_.qty.asc).list.map(_.name.get.trim)
      // arithmetic in a projection and a bulk update from an expression; the version of each changed row rises
      assertEquals(s.query[W15QItem].select(i => i.qty.col * 2 + 1).orderBy(_.qty.asc).list, Vector(5, 7, 15, 19))
      assertEquals(s.update[W15QItem].set(i => i.qty := i.qty.col + 10).where(i => trim(i.name.col) === "banana").execute(), 2)
      assertEquals(s.query[W15QItem].select(i => tuple(trim(i.name.col), i.qty.col)).orderBy(_.qty.asc).list,
        Vector(("apple", 3), ("carrot", 9), ("banana", 12), ("banana", 17)))
      assertEquals(s.query[W15QItem].where(_.qty > 10).list.map(_.version.get).distinct, Vector(1L))
      // a subquery on a root's query: ids, and named paths beside a lambda's
      assertEquals(names(s.query[W15QItem].where(_.id isIn s.query[W15QItem].where(_.tags.holds("fruit")).ids)), Vector("apple", "banana", "banana"))
      assertEquals(names(s.query[W15QItem].where(i => i.qty > 5 && Paths.named[W15QItem, Int]("qty") < 13)), Vector("carrot", "banana"))
      assertEquals(names(s.query[W15QItem].withPred(Paths.named[W15QItem, String]("name") like "car%")), Vector("carrot"))
      assertEquals(s.query[W15QItem].withSort(Paths.named[W15QItem, Int]("qty").desc).list.head.qty.get, 17)
      intercept[Exception](s.query[W15QItem].withPred(Paths.named[W15QItem, Int]("nope") > 1).list)
      // native DML
      assertEquals(s.execute(sql"update wp15q_item set qty = qty - ${10} where qty > ${10}"), 2)
      assertEquals(s.query[W15QItem].select(_.qty.col).orderBy(_.qty.asc).list, Vector(2, 3, 7, 9))
      assertEquals(s.execute(sql"delete from wp15q_item where qty = ${2}"), 1)
    d.readOnlySession:
      intercept[IllegalStateException](Session.current.execute(sql"delete from wp15q_item"))

  test("bulk updates from expressions, subqueries, named paths, native DML on PostgreSQL"):
    more(db)

  test("bulk updates from expressions, subqueries, named paths, native DML on SQLite"):
    val file = java.nio.file.Paths.get("target", "sqlite", "orm_wp15m.db")
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    val lite = SqliteJdbcSource.file(file)
    try more(new Database(lite, dialect = Sqlite.dialect))
    finally lite.close()

  test("a subquery on another root: references among a query's roots"):
    val (ids, _) = fixture(2, 1)
    db.session:
      val s = Session.current
      assertEquals(s.query[Order].where(_.customer isIn s.query[Customer].asRefs).list.map(_.id.get).toSet, ids.toSet)
      assertEquals(s.query[Order].where(_.customer isIn s.query[Customer].where(_.id isIn Seq(java.util.UUID.randomUUID())).asRefs).list, Vector.empty)