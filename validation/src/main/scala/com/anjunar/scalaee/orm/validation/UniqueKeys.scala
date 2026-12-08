package com.anjunar.scalaee.orm.validation

import scala.annotation.StaticAnnotation

import com.anjunar.scalaee.orm.{Root, UniqueViolation}
import com.anjunar.scalaee.property.ReadOnlyProperty
import com.anjunar.scalaee.property.path.{PathStep, PropertyPath}
import com.anjunar.scalaee.reflection.{Reflection, SymbolId}
import com.anjunar.scalaee.validation.{ConstraintViolationException, Default, Path, Violation, Violations}
import com.anjunar.scalaee.validation.metadata.ConstraintDescriptor
import com.anjunar.scalaee.validation.property.PropertyValueAccess

/** The constraint of a violation the database reported (1.1, WP8): a unique key, by its constraint's name. Not a
  * constraint Validation checks: the ORM builds its violations from a [[UniqueViolation]].
  */
final class UniqueKey(val constraint: String) extends StaticAnnotation

/** The members a database's unique keys hold (1.1, WP8, Validation's Q-V21): each constraint by its name and the
  * member's canonical path, so that a unique key the database refuses becomes a `Violation` whose `propertyPath` equals
  * the one Validation gives the same member, and `Violations.at(path)` finds both. Since WP13 a key is declared by
  * `@Unique`, its name derived (`<table>_<columns>_key`) or given; the application still pairs each name with its path.
  *
  * {{{
  * val keys = UniqueKeys("customer_email_key" -> PropertyPath[Customer](_.email))
  * keys.saving(customer)(session.save(customer))   // a duplicate e-mail: ConstraintViolationException at "email"
  * }}}
  *
  * A path is a chain of members from the root (an `@Embedded` member's included); one through a collection is refused,
  * since the database's failure does not say which element it was.
  */
final class UniqueKeys(keys: (String, PropertyPath[?, ?])*):
  private val byName: Map[String, PropertyPath[?, ?]] = keys.toMap

  for (name, path) <- keys do
    if path.steps.isEmpty || path.steps.exists(!_.isInstanceOf[PathStep.Member]) then
      throw new IllegalArgumentException(s"$name: ${path.render} is not a chain of members from the root; a unique key's failure names no element")

  /** The violation for `failure` on `root`, where the constraint is one of these keys and `root` the path's root. */
  def violation(failure: UniqueViolation, root: Root): Option[Violation] =
    val described = Reflection.registry.forClass(root.getClass)
    byName.get(failure.constraint).filter(p => described.exists(d => p.root.tpe.classSymbol.contains(d.id))).map { path =>
      val names = path.steps.collect { case PathStep.Member(n) => n }.toVector
      val (leaf, value) = walk(root, names)
      val descriptor = new ConstraintDescriptor(new UniqueKey(failure.constraint), UniqueKeys.Symbol, classOf[UniqueKey], "UniqueKey",
        Map("constraint" -> failure.constraint), UniqueKeys.Template, Vector(classOf[Default]), Vector.empty, false, false, Vector.empty,
        Vector.empty, Vector.empty)
      Violation(Path.of(names*), descriptor, UniqueKeys.Template, Map("constraint" -> failure.constraint), UniqueKeys.Message, value,
        described.fold(root.getClass.getName)(_.fullName), leaf).withPropertyPath(path)
    }

  /** The violations for `failure` on `root`, as Validation's result. */
  def violations(failure: UniqueViolation, root: Root): Option[Violations] =
    violation(failure, root).map(v => Violations(Vector(v), Vector.empty, Vector.empty))

  /** Runs `body` (a save of `root`); a unique key of these that the database refuses is thrown as Validation's
    * `ConstraintViolationException`, another `UniqueViolation` as it is.
    */
  def saving[A](root: Root)(body: => A): A =
    try body
    catch
      case e: UniqueViolation =>
        violations(e, root) match
          case Some(vs) =>
            val c = new ConstraintViolationException(vs)
            c.addSuppressed(e)  // its cause is fixed at construction
            throw c
          case None => throw e

  /** The owner of the last member and its value. */
  private def walk(root: AnyRef, names: Vector[String]): (AnyRef, Any) =
    var owner: AnyRef = root
    var value: Any    = root
    for (n, i) <- names.zipWithIndex do
      owner = value.asInstanceOf[AnyRef]
      value = PropertyValueAccess.default.logical(owner, n).flatMap(p => PropertyValueAccess.holder(p, owner)) match
        case Some(p: ReadOnlyProperty[?]) => p.get
        case _                            => null
    (owner, value)

object UniqueKeys:
  private val Symbol   = SymbolId("com/anjunar/scalaee/orm/validation/UniqueKey#")
  private val Template = "{com.anjunar.scalaee.orm.validation.UniqueKey.message}"
  private val Message  = "is taken already"
