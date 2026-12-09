package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.cdi.runtime.{Level, Validation}
import com.anjunar.scalaee.cdi.testkit.CdiTestKit
import com.anjunar.scalaee.json.mapper.{JsonMappingException, Problem, Problems}
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.rs.{StaleAggregateMapper, VersionRequiredMapper}
import com.anjunar.scalaee.orm.rs.json.StaleProblemsMapper
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.rs.cdi.RestCdiExtension

/** F-C4-12: the ORM's `@Provider`s as JAX-RS's CDI module makes them, beans built by CDI: no unsatisfied dependency,
  * and they still answer 409 and 428.
  */
class ProvidersCdiSuite extends munit.FunSuite:

  private val providers = Seq(Reflection.of[StaleProblemsMapper], Reflection.of[StaleAggregateMapper], Reflection.of[VersionRequiredMapper])

  test("the CDI validator over JAX-RS's CDI module and the ORM's providers: no problem of theirs"):
    val result = Validation.runSelected(Level.Deployment, providers, Seq(new RestCdiExtension()))
    val ours   = result.diagnostics.filter(d => (d.subject + " " + d.message).contains("com.anjunar.scalaee.orm"))
    assertEquals(ours, Seq.empty, result.diagnostics.map(_.render).mkString("\n"))
    assert(!result.diagnostics.exists(d => d.code == "C201" && d.message.contains("String")), result.diagnostics.map(_.render).mkString("\n"))
    for p <- providers do assert(result.beans.exists(_.contains(p.fullName)), s"${p.fullName} is a bean:\n${result.beans.mkString("\n")}")

  test("every class the ORM ships that CDI or JAX-RS's CDI module makes a bean: the three mappers and the interceptor"):
    def annotated(d: com.anjunar.scalaee.reflection.ClassDescriptor[?]) = d.declaredAnnotations.flatMap(_.instance).map(_.getClass.getName)
    val beanDefining = Set("Provider", "Path", "Interceptor", "Decorator", "Singleton", "ApplicationScoped", "RequestScoped",
      "Dependent", "SessionScoped")
    val shipped = Reflection.registry.classes
      .filter(d => d.fullName.startsWith("com.anjunar.scalaee.orm.") && !d.fullName.startsWith("com.anjunar.scalaee.orm.poc."))
      .filter(d => annotated(d).exists(n => beanDefining(n.substring(n.lastIndexOf('.') + 1))))
      .map(_.fullName).toSet
    assertEquals(shipped, (providers.map(_.fullName) :+ "com.anjunar.scalaee.orm.cdi.TransactionalInterceptor").toSet)
    // the interceptor's constructor takes CurrentSession, a bean OrmExtension adds (Wp10CdiSuite deploys it)
    val ctor = Reflection.registry.find("com.anjunar.scalaee.orm.cdi.TransactionalInterceptor").get.primaryConstructor.get
    assertEquals(ctor.parameters.map(_.name), Seq("current"))

  test("built by CDI, the mappers answer 409 and 428"):
    CdiTestKit.of(providers*).run { c =>
      val stale = c.select[StaleAggregateMapper].get.toResponse(new StaleAggregate("Order", UUID.randomUUID(), 3, "another writer"))
      assertEquals(stale.status, 409)
      assertEquals(c.select[VersionRequiredMapper].get.toResponse(new VersionRequired("Order", UUID.randomUUID(), "no version")).status, 428)
      val problems = c.select[StaleProblemsMapper].get
      val conflict = new JsonMappingException(new Problems(Vector(new Problem(Vector("version"), "stale", "stale",
        Map("property" -> "version", "version" -> 1L, "current" -> 2L)))))
      assertEquals(problems.toResponse(conflict).status, 409)
      val other = new JsonMappingException(new Problems(Vector(new Problem(Vector("note"), "invalid", "invalid"))))
      assertEquals(problems.toResponse(other).status, 400)
    }
