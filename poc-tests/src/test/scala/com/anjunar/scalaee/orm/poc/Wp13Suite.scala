package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.{ConstraintKind, IndexDef}
import com.anjunar.scalaee.orm.ddl.{DdlBackend, DdlManager, MigrationOptions, MigrationStatus, Planner}
import com.anjunar.scalaee.orm.schema.SchemaDiff
import com.anjunar.scalaee.orm.spi.ConnectionSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.reflection.Reflection

/** WP13 (docs/wp13/report.md): `@Unique`, composite `@Index`, `@Column`'s sizes, `@SchemaIds`, extra
  * indexes as no drift; on PostgreSQL and SQLite.
  */
class Wp13Suite extends LabSuite:

  private val roots = Seq(Reflection.of[W13Account], Reflection.of[W13Code])

  private def in(t: String) = SessionScope(tenant = Some(t))

  test("the schema: keys within the tenant, composite indexes, sizes, stable ids of the inherited columns"):
    val s = db.schema(roots*)
    val a = s.table("wp13_account").get
    def col(n: String) = a.columns.find(_.name == n).getOrElse(fail(s"no $n in ${a.columns.map(_.name)}"))
    assertEquals(col("nick_name").sqlType, "character varying(40)")
    assertEquals(col("balance").sqlType, "numeric(10,2)")
    assertEquals(col("display").sqlType, "text")
    assertEquals((col("id").id, col("version").id), (Some("wp13.id"), Some("wp13.version")))
    assertEquals(a.constraints.filter(_.kind == ConstraintKind.Unique).map(k => (k.name, k.columns)).sortBy(_._1), Vector(
      ("wp13_account_nick_key", Vector("tenant", "nick_name")),
      ("wp13_account_purpose_key", Vector("purpose")), // across the tenants
      ("wp13_account_tenant_email_key", Vector("tenant", "email")),
      ("wp13_account_tenant_id_key", Vector("tenant", "id")), // the tenant key of 8.1
      ("wp13_account_tenant_provider_subject_key", Vector("tenant", "provider", "subject"))))
    assertEquals(a.indexes.map(i => (i.name, i.columns)).sortBy(_._1), Vector(
      ("wp13_account_by_name", Vector("display")),
      ("wp13_account_created_by_idx", Vector("created_by")),
      ("wp13_account_purpose_hash_idx", Vector("purpose", "secret_hash"))))
    val c = s.table("wp13_code").get
    assertEquals(c.constraints.filter(_.kind == ConstraintKind.Unique).map(k => (k.name, k.columns)).sortBy(_._1), Vector(
      ("wp13_code_code_key", Vector("code")),
      ("wp13_code_scope_version_key", Vector("scope", "version"))))
    assertEquals(c.columns.find(_.name == "id").get.id, None)

  test("refused: an unknown member, a length on a number, a scale beyond the precision, a composite key on a member, two keys of one name"):
    def refused(d: com.anjunar.scalaee.reflection.ClassDescriptor[?]): String = intercept[MappingException](db.schema(d)).getMessage
    assert(refused(Reflection.of[BadW13Member]).contains("names nope"), refused(Reflection.of[BadW13Member]))
    assert(refused(Reflection.of[BadW13Length]).contains("@Column(length) is for a text member"))
    assert(refused(Reflection.of[BadW13Scale]).contains("exceeds its precision"))
    assert(refused(Reflection.of[BadW13Composite]).contains("a composite key goes on the class"))
    assert(refused(Reflection.of[BadW13Twice]).contains("are named same"))

  test("widening: a longer text, a text, more precision; a narrowing is refused"):
    assert(Planner.widening("character varying(40)", "character varying(80)"))
    assert(Planner.widening("character varying(40)", "text"))
    assert(Planner.widening("numeric(10,2)", "numeric(12,2)"))
    assert(Planner.widening("numeric(10,2)", "numeric"))
    assert(!Planner.widening("character varying(80)", "character varying(40)"))
    assert(!Planner.widening("text", "character varying(40)"))
    assert(!Planner.widening("numeric(10,2)", "numeric(10,3)"))

  test("the schema module keeps an extra index on request"):
    val expected = db.schema(roots*)
    val actual = expected.copy(tables = expected.tables.map(t =>
      if t.name == "wp13_code" then t.copy(indexes = t.indexes :+ IndexDef("operator_scope_idx", Vector("scope"))) else t))
    assertEquals(SchemaDiff(expected, actual).map(c => (c.kind, c.subject)), Vector(("drop index", "wp13_code.operator_scope_idx")))
    assertEquals(SchemaDiff(expected, actual, keepExtraIndexes = true), Vector.empty)

  private def keys(on: Database): Unit =
    on.recreateSchema(roots*)
    def account(t: String, email: String, nick: String, purpose: String): Unit = on.sessionIn(in(t)):
      val a = W13Account(); a.email.set(email); a.nickName.set(nick); a.provider.set(nick); a.purpose.set(purpose); a.subject.set(Some(email))
      a.balance.set(BigDecimal("12.34")); Session.current.save(a)
    account("ta", "x@example.org", "x", "p1")
    account("tb", "x@example.org", "x", "p2") // the same values in another tenant
    assertEquals(intercept[UniqueViolation](account("tb", "w@example.org", "w", "p1")).constraint, "wp13_account_purpose_key")
    assertEquals(intercept[UniqueViolation](account("ta", "x@example.org", "y", "p3")).constraint, "wp13_account_tenant_email_key")
    assertEquals(intercept[UniqueViolation](account("ta", "z@example.org", "x", "p4")).constraint, "wp13_account_nick_key")
    on.sessionIn(in("ta")):
      val a = Session.current.query[W13Account].list.head
      assertEquals(a.balance.get, BigDecimal("12.34"))
    def code(c: String, scope: String): Unit = on.session:
      val x = W13Code(); x.code.set(c); x.scope.set(scope); Session.current.save(x)
    code("a", "s")
    assertEquals(intercept[UniqueViolation](code("a", "t")).constraint, "wp13_code_code_key")

  test("PostgreSQL: a violated key is named, within the tenant"):
    keys(db)

  private def liteFile(n: String) =
    val file = java.nio.file.Paths.get("target", "sqlite", n)
    java.nio.file.Files.createDirectories(file.getParent)
    for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
    SqliteJdbcSource.file(file)

  test("SQLite: the same keys, named from the mapping"):
    val lite = liteFile("orm_wp13.db")
    try keys(new Database(lite, dialect = Sqlite.dialect))
    finally lite.close()

  test("the DDL manager creates keys and indexes, finds no drift, and takes an operator's index as none on request"):
    def check(on: Database, src: ConnectionSource, backend: DdlBackend): Unit =
      def run(text: String) = { val c = src.lease(); try c.query(text, Nil) finally c.release(false) }
      def clean() = for t <- Seq("wp13_account", "wp13_code", DdlManager.History) do run(on.dialect.dropTable(t))
      clean()
      try
        val m = new DdlManager(on, backend)
        assertEquals(m.migrate(roots*).status, MigrationStatus.Created)
        assertEquals(m.drift(), Vector.empty)
        assertEquals(m.migrate(roots*).status, MigrationStatus.NoChange)
        run("create index operator_scope_idx on wp13_code (scope)")
        assertEquals(m.drift(), Vector("wp13_code: the index on (scope) is not in the model"))
        assertEquals(m.drift(extraIndexes = true), Vector.empty)
        intercept[com.anjunar.scalaee.orm.ddl.MigrationRefused](m.migrate(roots*))
        assertEquals(m.migrate(MigrationOptions(extraIndexes = true), roots*).status, MigrationStatus.NoChange)
      finally clean()
    check(db, source, DdlBackend.postgresql)
    val lite = liteFile("orm_wp13_ddl.db")
    try check(new Database(lite, dialect = Sqlite.dialect), lite, Sqlite.ddl)
    finally lite.close()