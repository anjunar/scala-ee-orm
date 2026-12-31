package com.anjunar.scalaee.orm.validator

import java.sql.{DriverManager, SQLException}

import scala.collection.mutable
import scala.util.control.NonFatal

import com.anjunar.scalaee.orm.{Database, MappingException, Root, TableSource}
import com.anjunar.scalaee.orm.core.{Codec, EntityMapping, Mapping, Schema}
import com.anjunar.scalaee.orm.spi.Dialect
import com.anjunar.scalaee.orm.schema.SchemaManager
import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.ddl.{DdlBackend, DdlManager, MigrationOptions, MigrationSettings}
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.property.resolution.{LogicalProperty, PropertyResolver}
import com.anjunar.scalaee.reflection.{ClassDescriptor, ClassKind, ObjectDescriptor, PropertyKind, Reflection, SourcePosition, SourcePositions, SymbolId}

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
      catch case NonFatal(e) =>
        // the class or member the error names; the schema's classes where it names none (two of one table)
        out += Diagnostic("ORM005", Positions.named(e.getMessage).getOrElse(ok.map(_.name).mkString(", ")), e.getMessage)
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
            val collections = s.tree.size + s.links.size
            val texts = Vector(("load", s.loadRoots, 1), ("insert", s.insert, 1 + collections),
              ("save", s.update, 1 + 3 * collections), ("delete", s.delete, 2), ("lock", s.lock, 1)) ++
              s.tree.filterNot(_.eager).map(x => (s"load step ${x.path}", s.loadCollection(x), 1))
            // as a session of one space sends them, and one that reads every space the loads too (8.1.1)
            val sent = texts.map((what, sql, params) => (what, db.dialect.bind(sql, params, everySpace = false).sql)) ++
              (if !m.spaceScoped then Vector.empty
               else texts.filter(_._1.startsWith("load")).map((what, sql, params) =>
                 (s"$what in every space", db.dialect.bind(sql, params, everySpace = true).sql)))
            for (what, bound) <- sent do
              n += 1
              // a plain statement: pgJDBC leaves the text alone, PostgreSQL types the $n parameters from their casts
              try
                st.execute(s"prepare orm_verify_$n as $bound")
                st.execute(s"deallocate orm_verify_$n")
              catch case e: SQLException => out += Diagnostic("ORM101", s"${d.name} $what", s"${e.getSQLState} ${e.getMessage}")
          st.close()
        finally con.close()
        if out.isEmpty then
          for ch <- SchemaManager.differences(db, chosen*) do out += Diagnostic("ORM102", ch.subject, ch.toString.trim)
        out.toVector
      finally source.close()

/** Where a finding is declared (1.1, WP4, 10.4): the source positions Reflection's generator writes per module
  * (`SourcePositions`, Reflection's phase 6a), read from the class path of the forked JVM. A module generated without
  * them, or a subject that names no described class, has none.
  */
object Positions:

  /** Every position of every module the registry lists whose resource is on `loader`'s class path. */
  def load(loader: ClassLoader): Map[SymbolId, SourcePosition] =
    Reflection.registry.modules.iterator.flatMap { m =>
      Option(loader.getResourceAsStream(SourcePositions.resource(m.id))).map { in =>
        try SourcePositions.parse(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8), m.id)
        finally in.close()
      }
    }.foldLeft(Map.empty[SymbolId, SourcePosition])(_ ++ _)

  /** The class or `Class.member` before the message's first colon, after the prefix of the ORM's own exceptions (1.2). */
  private[validator] def named(message: String): Option[String] =
    Option(message).map(_.stripPrefix("[scala-ee-orm] ").takeWhile(_ != ':')).filter(_.matches("[\\w$]+(\\.[\\w$]+)*"))

  private val InlinePosition = """^(?:\[scala-ee-orm\] )?(.+):(\d+):(\d+):""".r.unanchored

  private def inlinePosition(message: String): Option[String] =
    Option(message) match
      case Some(InlinePosition(file, line, col)) => Some(s"${file.trim}:$line:$col")
      case _ => None

  /** The position of what `d` names: an inline definition position (`DefinitionPosition`), else the `Class.member`
    * before the message's first colon if it has that form (a mapping error names the member it refuses) and the class is
    * described, else the subject's first word; a member by its class's properties, a table definition object where one
    * exists, the class otherwise. For a deeper path (`Order.lines.discounts`) the class of the first segment.
    */
  def of(d: Diagnostic, positions: Map[SymbolId, SourcePosition]): Option[SourcePosition] =
    (named(d.message).toVector :+ d.subject.takeWhile(_ != ' ')).iterator.flatMap(position(_, positions)).nextOption()

  /** The position of `name`, a class or a path that begins with one. */
  private def position(name: String, positions: Map[SymbolId, SourcePosition]): Option[SourcePosition] =
    val path    = name.split('.').toVector
    val classes = Reflection.registry.classes.iterator.filter(c => c.name == path.head || c.fullName == path.head).toVector
    classes.sortBy(c => if c.kind == ClassKind.Class then 0 else 1).headOption.flatMap { c =>
      val member =
        if path.size == 2 then c.properties.find(_.name == path(1)).flatMap(p => positions.get(p.id)) else None
      lazy val tableObject = TableSource.discovered.find(_.model.id == c.id).flatMap { src =>
        Reflection.registry.forClass(src.getClass).flatMap(od => positions.get(od.id))
      }
      member.orElse(tableObject).orElse(positions.get(c.id))
    }

  /** `d` as the task prints it, with its position where one is known. */
  def render(d: Diagnostic, positions: Map[SymbolId, SourcePosition]): String =
    inlinePosition(d.message).orElse(of(d, positions).map(_.toString)).fold(d.toString)(p => s"$d ($p)")

object MigrationPreview:
  /** `ormMigrationPreview` (14.6): what the ORM DDL manager would do on the database at `url` (PostgreSQL by pgJDBC,
    * SQLite by `jdbc:sqlite:`), read without a lock and without a change. The task knows no approvals, backfills or
    * hooks of the application's code, so what it reports as blocked may be what the application's migration
    * declares.
    */
  def apply(url: String, roots: Seq[ClassDescriptor[?]]): Vector[String] = apply(url, roots, None)

  /** The same with the application's options (1.1, WP4): `settings` names an object, described by Reflection, that
    * extends `MigrationSettings`; its approvals, backfills and hooks take part in the plan as in the application's
    * migration (nothing runs).
    */
  def apply(url: String, roots: Seq[ClassDescriptor[?]], settings: Option[String]): Vector[String] =
    val options = settings.fold(MigrationOptions())(settingsOf(_).options)
    val sqlite = url.startsWith("jdbc:sqlite:")
    val source: com.anjunar.scalaee.orm.spi.ConnectionSource =
      if sqlite then new SqliteJdbcSource(url) else new JdbcSource(url)
    try
      val db      = if sqlite then new Database(source, dialect = Sqlite.dialect) else new Database(source)
      val chosen  = if roots.isEmpty then OrmValidator.roots(db.mapping) else roots.toVector
      val manager = new DdlManager(db, if sqlite then Sqlite.ddl else DdlBackend.postgresql)
      val plan    = manager.preview(options, chosen*)
      val lines   = Vector.newBuilder[String]
      lines += s"[orm] migration preview of ${chosen.size} root class(es) on ${if sqlite then "SQLite" else "PostgreSQL"}: " +
        s"${plan.status}, revision ${plan.revision}, fingerprint ${plan.fingerprint.take(12)}"
      for o <- plan.ops do lines += s"  ${o.risk} ${o.describe}${o.approval.fold("")(a => s" (needs $a)")}"
      for s <- plan.statements do lines += s"  SQL $s"
      for b <- plan.blockers do lines += s"  BLOCKED $b"
      if plan.blocked then
        lines += (settings match
          case Some(s) => s"[orm] blocked with the options of $s"
          case None    => "[orm] blocked as far as this task can see: the application's approvals, backfills and hooks are not known to it (ormMigrationSettings)")
      lines.result()
    finally source.close()

  /** The object `name` as `MigrationSettings`, through Reflection's registry (no run-time reflection). */
  def settingsOf(name: String): MigrationSettings =
    Reflection.registry.classes.find(_.fullName == name) match
      case Some(o: ObjectDescriptor[?]) => o.instance match
        case s: MigrationSettings => s
        case _ => throw new IllegalArgumentException(s"$name does not extend com.anjunar.scalaee.orm.ddl.MigrationSettings")
      case Some(_) => throw new IllegalArgumentException(s"$name is not an object")
      case None    => throw new IllegalArgumentException(s"$name: no object of that name is described by Reflection")

/** The forked entry point of the sbt tasks: `validate [root class …]`, or `verify <jdbc url> [root class …]`; without
  * root classes every concrete root the registry describes. Prints the diagnostics; exits with 1 if there are any, with
  * 2 on a wrong call.
  */
object Main:
  def main(args: Array[String]): Unit =
    def usage(msg: String): Nothing =
      System.err.println(s"$msg\nusage: validate [root class …] | verify <jdbc url> [root class …] | preview <jdbc url> [--settings <object>] [root class …]")
      sys.exit(2)
    def rootsOf(names: List[String]): Vector[ClassDescriptor[?]] =
      names.toVector.map(n => Reflection.registry.classes.find(_.fullName == n).getOrElse(usage(s"$n: not described by Reflection")))
    val (found, chosen) = args.toList match
      case "validate" :: names      => val r = rootsOf(names); (OrmValidator.validate(r), r)
      case "verify" :: url :: names => val r = rootsOf(names); (OrmValidator.verify(url, r), r)
      case "preview" :: url :: "--settings" :: settings :: names =>
        MigrationPreview(url, rootsOf(names), Some(settings)).foreach(println)
        sys.exit(0)
      case "preview" :: url :: names =>
        MigrationPreview(url, rootsOf(names)).foreach(println)
        sys.exit(0)
      case _                        => usage("no command")
    val positions = if found.isEmpty then Map.empty[SymbolId, SourcePosition] else Positions.load(getClass.getClassLoader)
    found.foreach(d => println(Positions.render(d, positions)))
    val n = if chosen.nonEmpty then chosen.size else OrmValidator.roots(new Mapping(new PropertyResolver)).size
    if found.isEmpty then println(s"[orm] $n root class(es), no findings")
    else sys.exit(1)
