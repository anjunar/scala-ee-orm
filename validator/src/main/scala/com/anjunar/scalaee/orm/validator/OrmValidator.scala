package com.anjunar.scalaee.orm.validator

import java.sql.{DriverManager, SQLException}

import scala.collection.mutable
import scala.util.control.NonFatal

import com.anjunar.scalaee.orm.{Database, MappingException, Root}
import com.anjunar.scalaee.orm.core.{Codec, EntityMapping, Mapping, Schema}
import com.anjunar.scalaee.orm.spi.Dialect
import com.anjunar.scalaee.orm.schema.SchemaManager
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.ddl.{DdlBackend, DdlManager}
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.property.resolution.{LogicalProperty, PropertyResolver}
import com.anjunar.scalaee.reflection.{ClassDescriptor, ClassKind, PropertyKind, Reflection}

/** A finding of the build-time checks (docs/ARCHITECTURE.md 10.4), with a stable code. */
final case class Diagnostic(code: String, subject: String, message: String):
  override def toString: String = s"[$code] $subject: $message"

/** `ormValidate` and `ormVerify` (10.4). `validate` needs no database: it builds the mapping of every root class the
  * registry describes, derives the schema and renders every statement. `verify` also prepares every statement the
  * ORM can send for every root type against a real database (`PREPARE`, nothing runs) and compares the schema, so that
  * a mapping that does not fit the schema fails the build and not a request.
  *
  * Codes: ORM001 a mapping error; ORM002 (a reference to a class that is no root) is a compile error, `Ref[T <: Root]`; ORM003 a `@BatchSize` below 1;
  * ORM004 a persistent member that is not a stable `val`; ORM005 the schema cannot be derived; ORM006 a statement
  * cannot be rendered; ORM007 an `@Owner` member the mapping refuses (1.1, 14.3); ORM008 `@Localized` on a member not stored as text (1.1, D-I4); ORM009 an annotation of the ORM present without an instance, Reflection older than 1.1 (1.1, F-C4-2); ORM101 a statement the database refuses; ORM102 the schema differs.
  */
object OrmValidator:

  /** The concrete classes the registry describes that extend `Root`. */
  def roots(mapping: Mapping): Vector[ClassDescriptor[?]] =
    Reflection.registry.classes.iterator
      .filter(d => d.kind == ClassKind.Class && !d.modifiers.isAbstract && mapping.isRoot(d))
      .toVector.sortBy(_.fullName)

  def validate(roots: Seq[ClassDescriptor[?]] = Vector.empty): Vector[Diagnostic] =
    val mapping = new Mapping(new PropertyResolver)
    val chosen  = if roots.isEmpty then this.roots(mapping) else roots.toVector
    val out     = mutable.ArrayBuffer.empty[Diagnostic]
    val good    = Vector.newBuilder[ClassDescriptor[?]]
    for d <- chosen do
      try
        val m = mapping.of(d)
        checkTree(mapping, m, out)
        try Dialect.postgresql.statements(m.base, Nil).loadRoots // the default dialect's texts (Q-O16)
        catch case NonFatal(e) => out += Diagnostic("ORM006", d.name, e.getMessage)
        good += d
      catch
        case e: MappingException => out += Diagnostic(codeOf(e), d.name, e.getMessage)
        case NonFatal(e)         => out += Diagnostic("ORM001", d.name, s"${e.getClass.getSimpleName}: ${e.getMessage}")
    val ok = good.result()
    if ok.nonEmpty then
      try Schema.derive(mapping, ok)
      catch case NonFatal(e) => out += Diagnostic("ORM005", ok.map(_.name).mkString(", "), e.getMessage)
    out.toVector

  /** The code of a mapping error: ORM009, ORM007, ORM008 by what it names, else ORM001. */
  private[orm] def codeOf(e: MappingException): String =
    val m = String.valueOf(e.getMessage)
    if m.contains(Mapping.noInstanceHint) then "ORM009"
    else if m.contains("@Owner") then "ORM007"
    else if m.contains("@Localized") then "ORM008"
    else "ORM001"
  private def checkTree(mapping: Mapping, root: EntityMapping, out: collection.mutable.Growable[Diagnostic]): Unit =
    for m <- root +: root.tree.map(_.element) do
      // a `var` holding a property is not a logical property, so the mapping would leave it out without a word
      for p <- m.descriptor.properties if p.kind == PropertyKind.Var && p.runtimeClass.getName.startsWith("com.anjunar.scalaee.property.") do
        out += Diagnostic("ORM004", s"${m.descriptor.name}.${p.name}", "a persistent member is a val (Property 13.6); this var is not mapped")
      for c <- m.columns do
        if !stable(c.property) then
          out += Diagnostic("ORM004", s"${m.descriptor.name}.${c.name}", "a persistent member is a val (Property 13.6)")
      for c <- m.collections do
        if c.batchSize.exists(_ < 1) then
          out += Diagnostic("ORM003", c.path, s"@BatchSize(${c.batchSize.get}): at least 1 (Q-O14)")
        if !stable(c.property) then out += Diagnostic("ORM004", c.path, "a persistent member is a val (Property 13.6)")
    if root.batchSize.exists(_ < 1) then
      out += Diagnostic("ORM003", root.descriptor.name, s"@BatchSize(${root.batchSize.get}): at least 1 (Q-O14)")

  private def stable(p: LogicalProperty[Any]): Boolean = p.isStable

  /** `ormVerify`: `validate`, then every statement of every root prepared against the database at `url` (pgJDBC), then
    * the schema compared.
    */
  def verify(url: String, roots: Seq[ClassDescriptor[?]] = Vector.empty): Vector[Diagnostic] =
    val first = validate(roots)
    if first.nonEmpty then first
    else
      val source = new JdbcSource(url)
      try
        val db     = new Database(source)
        val chosen = if roots.isEmpty then this.roots(db.mapping) else roots.toVector
        val out    = mutable.ArrayBuffer.empty[Diagnostic]
        val con    = DriverManager.getConnection(url)
        var n      = 0
        try
          val st = con.createStatement()
          for d <- chosen do
            val m = db.mappingOf(d)
            val s = db.statements(m)
            val texts = Vector("load" -> s.loadRoots, "insert" -> s.insert, "save" -> s.update, "delete" -> s.delete,
              "lock" -> s.lock) ++ s.tree.filterNot(_.eager).map(x => s"load step ${x.path}" -> s.loadCollection(x))
            for (what, sql) <- texts do
              n += 1
              // a plain statement: pgJDBC leaves the text alone, PostgreSQL types the $n parameters from their casts
              try
                st.execute(s"prepare orm_verify_$n as $sql")
                st.execute(s"deallocate orm_verify_$n")
              catch case e: SQLException => out += Diagnostic("ORM101", s"${d.name} $what", s"${e.getSQLState} ${e.getMessage}")
          st.close()
        finally con.close()
        if out.isEmpty then
          for ch <- SchemaManager.differences(db, chosen*) do out += Diagnostic("ORM102", ch.subject, ch.toString.trim)
        out.toVector
      finally source.close()

object MigrationPreview:
  /** `ormMigrationPreview` (14.6): what the ORM DDL manager would do on the database at `url` (PostgreSQL by pgJDBC,
    * SQLite by `jdbc:sqlite:`), read without a lock and without a change. The task knows no approvals, backfills or
    * hooks of the application's code, so what it reports as blocked may be what the application's migration
    * declares.
    */
  def apply(url: String, roots: Seq[ClassDescriptor[?]]): Vector[String] =
    val sqlite = url.startsWith("jdbc:sqlite:")
    val source: com.anjunar.scalaee.orm.spi.ConnectionSource =
      if sqlite then new SqliteJdbcSource(url) else new JdbcSource(url)
    try
      val db      = if sqlite then new Database(source, dialect = Sqlite.dialect) else new Database(source)
      val chosen  = if roots.isEmpty then OrmValidator.roots(db.mapping) else roots.toVector
      val manager = new DdlManager(db, if sqlite then Sqlite.ddl else DdlBackend.postgresql)
      val plan    = manager.preview(chosen*)
      val lines   = Vector.newBuilder[String]
      lines += s"[orm] migration preview of ${chosen.size} root class(es) on ${if sqlite then "SQLite" else "PostgreSQL"}: " +
        s"${plan.status}, revision ${plan.revision}, fingerprint ${plan.fingerprint.take(12)}"
      for o <- plan.ops do lines += s"  ${o.risk} ${o.describe}${o.approval.fold("")(a => s" (needs $a)")}"
      for s <- plan.statements do lines += s"  SQL $s"
      for b <- plan.blockers do lines += s"  BLOCKED $b"
      if plan.blocked then
        lines += "[orm] blocked as far as this task can see: the application's approvals, backfills and hooks are not known to it"
      lines.result()
    finally source.close()

/** The forked entry point of the sbt tasks: `validate [root class …]`, or `verify <jdbc url> [root class …]`; without
  * root classes every concrete root the registry describes. Prints the diagnostics; exits with 1 if there are any, with
  * 2 on a wrong call.
  */
object Main:
  def main(args: Array[String]): Unit =
    def usage(msg: String): Nothing =
      System.err.println(s"$msg\nusage: validate [root class …] | verify <jdbc url> [root class …] | preview <jdbc url> [root class …]")
      sys.exit(2)
    def rootsOf(names: List[String]): Vector[ClassDescriptor[?]] =
      names.toVector.map(n => Reflection.registry.classes.find(_.fullName == n).getOrElse(usage(s"$n: not described by Reflection")))
    val (found, chosen) = args.toList match
      case "validate" :: names      => val r = rootsOf(names); (OrmValidator.validate(r), r)
      case "verify" :: url :: names => val r = rootsOf(names); (OrmValidator.verify(url, r), r)
      case "preview" :: url :: names =>
        MigrationPreview(url, rootsOf(names)).foreach(println)
        sys.exit(0)
      case _                        => usage("no command")
    found.foreach(d => println(d))
    val n = if chosen.nonEmpty then chosen.size else OrmValidator.roots(new Mapping(new PropertyResolver)).size
    if found.isEmpty then println(s"[orm] $n root class(es), no findings")
    else sys.exit(1)
