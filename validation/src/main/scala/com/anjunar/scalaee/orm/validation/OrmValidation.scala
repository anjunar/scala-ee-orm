package com.anjunar.scalaee.orm.validation

import com.anjunar.scalaee.orm.{Ref, Root}
import com.anjunar.scalaee.orm.spi.Validator as OrmValidator
import com.anjunar.scalaee.property.{ReadOnlyListProperty, ReadOnlyMapProperty, ReadOnlyProperty, ReadOnlySetProperty}
import com.anjunar.scalaee.validation.{ValidatorFactory, Validator}
import com.anjunar.scalaee.validation.property.PropertyValueAccess
import com.anjunar.scalaee.validation.spi.TraversalPolicy

/** Scala EE Validation in the ORM (docs/ARCHITECTURE.md 8.3, Validation 9.6, XR-V4): `save` validates the aggregate
  * before any SQL through the `Validator` SPI, and validating never loads.
  *
  * {{{
  * val factory = OrmValidation.factory()                       // PropertyValueAccess and the ORM's traversal policy
  * val db      = new Database(source, validator = OrmValidation.validator(factory.validator))
  * }}}
  */
object OrmValidation:

  /** Stops where validating would load or leave the aggregate (Validation 6.7): a collection that is not loaded is not
    * read (`isLoaded` does not load, Property 7.9), and a `Ref` is never followed, loaded or not, since the referenced
    * root is another aggregate, validated when it is saved (8.3).
    */
  val traversal: TraversalPolicy = new TraversalPolicy:
    def isReachable(owner: AnyRef, property: String): Boolean =
      holder(owner, property) match
        case Some(l: ReadOnlyListProperty[?]) => l.isLoaded
        case Some(s: ReadOnlySetProperty[?])  => s.isLoaded
        case Some(m: ReadOnlyMapProperty[?, ?]) => m.isLoaded
        case _                                => true
    def isCascadable(owner: AnyRef, property: String): Boolean =
      isReachable(owner, property) && (holder(owner, property) match
        case Some(p: ReadOnlyProperty[?]) => p.get match
            case _: Ref[?]          => false
            case Some(_: Ref[?])    => false
            case _                  => true
        case _ => true)

  private def holder(owner: AnyRef, property: String): Option[AnyRef] =
    PropertyValueAccess.default.logical(owner, property).flatMap(p => PropertyValueAccess.holder(p, owner))

  /** A factory that reads properties as values and traverses as the ORM needs; `customize` adds catalogs, a locale, … */
  def factory(customize: ValidatorFactory.Builder => ValidatorFactory.Builder = identity): ValidatorFactory =
    customize(ValidatorFactory.builder.valueAccess(PropertyValueAccess.default).traversal(traversal)).build()

  /** The ORM's validation hook over `validator` with `groups` (`Default` when none): a violation is thrown as
    * `ConstraintViolationException` and nothing is written.
    */
  def validator(validator: Validator, groups: Class[?]*): OrmValidator = new OrmValidator:
    def validate(root: Root): Unit = validator.validate(root, groups*).orThrow()
