package com.anjunar.scalaee.orm.poc

import scala.collection.mutable

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.{AggregateStatements, EntityMapping, QueryCompiler, SchemaDef}
import com.anjunar.scalaee.orm.spi.{Dialect, FailureKind, SqlFailure}

/** Q-O16 (14.4): every statement, query, binding and failure of a session goes through `Database.dialect`. A dialect
  * that delegates to PostgreSQL's and counts its calls stands in for another database.
  */
class DialectSuite extends LabSuite:

  private final class Counting(d: Dialect) extends Dialect:
    val calls = mutable.LinkedHashMap.empty[String, Int]
    private def hit[A](what: String)(a: => A): A = { calls(what) = calls.getOrElse(what, 0) + 1; a }
    def name: String = "counting"
    def statements(root: EntityMapping, locales: Seq[String]): AggregateStatements = hit("statements")(d.statements(root, locales))
    def compiler(root: EntityMapping, locales: Seq[String]): QueryCompiler      = hit("compiler")(d.compiler(root, locales))
    def bind(sql: String, params: Int): (String, Boolean, Boolean)               = hit("bind")(d.bind(sql, params))
    def placeholder(i: Int): String                                              = hit("placeholder")(d.placeholder(i))
    def rowsAsJson(select: String): String                                       = hit("rowsAsJson")(d.rowsAsJson(select))
    def ids(ids: Iterable[java.util.UUID]): String                               = hit("ids")(d.ids(ids))
    def failure(f: SqlFailure): FailureKind                                      = hit("failure")(d.failure(f))
    def create(schema: SchemaDef): Vector[String]                                = hit("create")(d.create(schema))
    def dropTable(table: String): String                                         = hit("dropTable")(d.dropTable(table))

  test("Database takes a dialect; PostgreSQL is the default, and a session reaches the database only through it"):
    assertEquals(db.dialect.name, "postgresql")
    assert(db.dialect eq Dialect.postgresql)
    val (ids, _) = fixture(1, 3)
    val counting = new Counting(Dialect.postgresql)
    val ddb      = new Database(source, dialect = counting)
    ddb.session:
      val s = Session.current
      val o = s.get[Order](ids.head)
      assertEquals(o.lines.size, 3)
      o.note.set(Some("through the dialect"))
      s.save(o)
      assert(s.query[Order].where(o => o.note.isDefined).list.map(_.id.get).contains(ids.head))
      assertEquals(s.rows(sql"select ${"x"}::text as one").map(_.render), Vector("""{"one":"x"}"""))
      val c = Customer(); c.name.set("referenced"); s.save(c)
      val r = Order(); r.customer.set(Ref.of(c)); s.save(r)
      intercept[StillReferenced](s.delete(c))
    for what <- Seq("statements", "compiler", "bind", "placeholder", "rowsAsJson", "ids", "failure") do
      assert(counting.calls.getOrElse(what, 0) > 0, s"$what was not asked: ${counting.calls}")
