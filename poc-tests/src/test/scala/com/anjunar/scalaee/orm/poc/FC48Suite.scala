package com.anjunar.scalaee.orm.poc

import java.math.BigDecimal
import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.validation.OrmValidation
import com.anjunar.scalaee.property.path.PropertyPath
import com.anjunar.scalaee.validation.{Default, Path}

/** F-C4-8: an empty `Ref` is absent to Validation through `OrmValidation.valueAccess`: `@NotNull` refuses it (in its
  * groups), `@Null` accepts it, other constraints pass it; the violation's path is the canonical one of WP8.
  */
class FC48Suite extends munit.FunSuite:

  private val validator = OrmValidation.factory().validator
  private def ref[T <: Root](): Ref[T] = Ref[T](UUID.randomUUID())

  test("@NotNull on a Ref: empty refused, set accepted; @Null takes an empty one"):
    val p = new FcProduct
    p.priceAmount.set(new BigDecimal("-1"))
    val v = validator.validate(p)
    assertEquals(v.all.map(_.path.render).toSet, Set("shop", "priceAmount"), v.lines.mkString("\n"))
    assertEquals(v.at(PropertyPath[FcProduct](_.shop)).map(_.constraint.name), Vector("NotNull"))
    assertEquals(v.at(PropertyPath[FcProduct](_.shop)).map(_.path), Vector(Path.of("shop")))
    p.shop.set(ref())
    p.priceAmount.set(BigDecimal.ONE)
    assert(validator.validate(p).isEmpty, validator.validate(p).lines.mkString("\n"))
    p.replacedBy.set(ref())
    assertEquals(validator.validate(p).all.map(_.path.render), Vector("replacedBy"), "@Null refuses a set reference")

  test("the stack's Publication group: an empty image or poster is refused in the group only"):
    val g = new FcGalleryItem
    val y = new FcYouTubeItem
    assert(validator.validate(g).isEmpty, "Default: not checked")
    assertEquals(validator.validate(g, classOf[FcPublication]).at(PropertyPath[FcGalleryItem](_.image)).size, 1)
    assertEquals(validator.validate(y, classOf[FcPublication]).all.map(_.path.render), Vector("poster"))
    g.image.set(ref())
    y.poster.set(ref())
    assert(validator.validate(g, classOf[FcPublication], classOf[Default]).isEmpty)
    assert(validator.validate(y, classOf[FcPublication]).isEmpty)

  test("the ORM's save hook refuses an empty shop before any SQL"):
    val hook = OrmValidation.validator(validator)
    val e = intercept[com.anjunar.scalaee.validation.ConstraintViolationException](hook.validate(new FcProduct))
    assert(e.violations.at(PropertyPath[FcProduct](_.shop)).nonEmpty, e.violations.lines.mkString("\n"))