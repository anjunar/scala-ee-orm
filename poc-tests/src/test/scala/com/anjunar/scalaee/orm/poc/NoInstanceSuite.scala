package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.{Column, MappingException}
import com.anjunar.scalaee.orm.core.Mapping
import com.anjunar.scalaee.orm.validator.OrmValidator
import com.anjunar.scalaee.reflection.{Annotation, AnnotationData, AnnotationSite, AnnotationValue, SymbolId}

/** F-C4-2 (ORM009): an annotation of the ORM's own that Reflection describes without an instance, as Reflection 1.0
  * describes `@Column("x")` (a secondary constructor since WP13), is a model error and never read past. The missing
  * instance is simulated: Reflection 1.1, which this build uses, gives `@Column("x")` one.
  */
class NoInstanceSuite extends munit.FunSuite:

  private final class Occurrence(symbol: String, typed: Option[Any]) extends Annotation:
    def annotationType: SymbolId                 = SymbolId(symbol)
    def data: AnnotationData                     = AnnotationData(annotationType, Seq("name"), Seq(AnnotationValue.Str("x")))
    def site: AnnotationSite                     = AnnotationSite.ConstructorParameter
    def targets: Seq[SymbolId]                   = Nil
    def values: Map[String, AnnotationValue]     = Map("name" -> AnnotationValue.Str("x"))
    def isExplicit(name: String): Boolean        = name == "name"
    def metaAnnotations: Seq[Annotation]         = Nil
    def instance: Option[Any]                    = typed
    def source: SymbolId                         = SymbolId("com/acme/Account#")
    def isInherited: Boolean                     = false

  test("an ORM annotation without an instance fails the model, naming the annotation, the member and the cause"):
    val e = intercept[MappingException](
      Mapping.requireInstances(Seq(new Occurrence("com/anjunar/scalaee/orm/Column#", None)), "Account.nickName")
    )
    assert(e.getMessage.contains("Account.nickName: @Column has no instance; "), e.getMessage)
    assert(e.getMessage.contains("Reflection older than 1.1 cannot instantiate secondary annotation constructors"), e.getMessage)
    assert(e.getMessage.contains("move the reflection version (build or sbt plugin) to 1.1"), e.getMessage)
    assertEquals(OrmValidator.codeOf(e), "ORM009")

  test("with an instance, or another package's annotation without one, nothing is refused"):
    Mapping.requireInstances(Seq(new Occurrence("com/anjunar/scalaee/orm/Column#", Some(new Column("x")))), "Account.nickName")
    Mapping.requireInstances(Seq(new Occurrence("com/acme/Audited#", None)), "Account.nickName")
    Mapping.requireInstances(Seq(new Occurrence("com/anjunar/scalaee/orm/policy/Shared#", None)), "Account.nickName")

  test("the real descriptors of this build carry their instances: @Column(\"x\") maps under its name"):
    val m = new Mapping(new com.anjunar.scalaee.property.resolution.PropertyResolver).of(com.anjunar.scalaee.reflection.Reflection.of[W13Account])
    assert(m.columns.exists(_.column == "display"), m.columns.map(_.column).toString)