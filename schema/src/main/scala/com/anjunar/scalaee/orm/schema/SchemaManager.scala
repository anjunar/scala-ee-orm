package com.anjunar.scalaee.orm.schema

import com.anjunar.scalaee.orm.{Database, DatabaseError}
import com.anjunar.scalaee.orm.core.SchemaDef
import com.anjunar.scalaee.orm.spi.SqlFailure
import com.anjunar.scalaee.reflection.ClassDescriptor

/** What start-up does with the schema (docs/ARCHITECTURE.md 9). */
enum SchemaMode:
  /** Compare and report; change nothing. Any difference fails start-up. */
  case Validate
  /** Apply the safe changes (additive ones and renames), in one transaction; an unsafe one left over fails start-up. */
  case ApplySafe
  /** Compare and answer the statements of every change, safe or not, for a person to review and run. */
  case Plan

/** The database's schema does not fit the mapping. */
final class SchemaMismatch(val changes: Vector[Change])
    extends RuntimeException(s"the schema differs from the mapping in ${changes.size} point(s):\n  " + changes.mkString("\n  "))

/** The schema module (9): the successor of the existing application's DDL manager. The schema is derived from the
  * mapping of `roots`; `@SchemaId` makes a renamed class or member a rename. Hand-written migration files stay possible
  * beside it: `validate` then checks that they produced what the mapping expects (Q-O9). It reads PostgreSQL's
  * catalogue and writes its DDL: the default dialect's (Q-O16, 14.4).
  *
  * {{{
  * SchemaManager.run(db, SchemaMode.ApplySafe, Reflection.of[Order], Reflection.of[Customer], Reflection.of[Product])
  * }}}
  */
object SchemaManager:

  /** The mapping's schema. */
  def expected(db: Database, roots: Seq[ClassDescriptor[?]]): SchemaDef = db.schema(roots*)

  /** The differences, safe ones first by phase. Empty when the database fits. */
  def differences(db: Database, roots: ClassDescriptor[?]*): Vector[Change] =
    // PostgreSQL's catalogue and DDL; another dialect brings its own reading of the schema (Q-O16, 14.4)
    if db.dialect.name != "postgresql" then
      throw new UnsupportedOperationException(s"[scala-ee-orm-schema] reads PostgreSQL's catalogue; the dialect ${db.dialect.name} has no schema module yet")
    SchemaDiff(expected(db, roots), Catalog.read(db.source))

  /** `validate`: throws [[SchemaMismatch]] if there is any difference. */
  def validate(db: Database, roots: ClassDescriptor[?]*): Unit =
    val d = differences(db, roots*)
    if d.nonEmpty then throw new SchemaMismatch(d)

  /** `plan`: the statements of every change, in order. */
  def plan(db: Database, roots: ClassDescriptor[?]*): Vector[String] = differences(db, roots*).flatMap(_.sql)

  /** `apply-safe`: runs the safe changes in one transaction and answers them; then fails with [[SchemaMismatch]] if
    * unsafe ones remain (which `plan` prints). Nothing is applied if one statement fails.
    */
  def applySafe(db: Database, roots: ClassDescriptor[?]*): Vector[Change] =
    val (safe, unsafe) = differences(db, roots*).partition(_.safe)
    if safe.nonEmpty then
      val c = db.source.lease()
      var broken = false
      try
        c.begin()
        try
          for ch <- safe; s <- ch.sql do
            try c.query(s, Nil)
            catch case f: SqlFailure => throw new DatabaseError(f.sqlState, s"${f.getMessage} in: $s", f)
          c.commit()
        catch
          case t: Throwable =>
            try c.rollback() catch case _: Throwable => broken = true
            throw t
      finally c.release(broken)
    if unsafe.nonEmpty then throw new SchemaMismatch(unsafe)
    safe

  /** Start-up: runs `mode`; answers the changes applied (`ApplySafe`) or found (`Plan`). */
  def run(db: Database, mode: SchemaMode, roots: ClassDescriptor[?]*): Vector[Change] = mode match
    case SchemaMode.Validate  => validate(db, roots*); Vector.empty
    case SchemaMode.ApplySafe => applySafe(db, roots*)
    case SchemaMode.Plan      => differences(db, roots*)
