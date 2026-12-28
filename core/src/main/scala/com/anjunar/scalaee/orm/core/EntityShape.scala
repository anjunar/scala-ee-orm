package com.anjunar.scalaee.orm.core

import com.anjunar.scalaee.orm.{MappingException, Uuid7}
import com.anjunar.scalaee.reflection.{ClassDescriptor, Constructor, Invocability, Reflection, Type}

/** How a mapped row becomes an entity. Mutable entities are allocated and filled by the session. Constructor values
  * receive all their scalar, embedded and owned data at once.
  */
private[orm] sealed trait EntityShape:
  def emptyInstance(): Any
  def instantiate(columns: Map[String, Any], owned: Map[String, Any]): Any

private[core] final class PropertyShape(mapping: EntityMapping) extends EntityShape:
  private val constructor = mapping.descriptor.constructors.find(_.parameters.isEmpty)

  def emptyInstance(): Any =
    val c = constructor.getOrElse(throw new MappingException(s"${mapping.descriptor.name} needs a constructor without parameters"))
    Uuid7.whileFilling(c.newInstance())

  def instantiate(columns: Map[String, Any], owned: Map[String, Any]): Any =
    val value = emptyInstance()
    mapping.columns.foreach(c => c.write(value, columns(c.name)))
    mapping.collections.foreach(c => owned.get(c.name).foreach(v => c.setElements(value, v.asInstanceOf[Vector[Any]])))
    value

private[core] final class CaseClassShape(mapping: EntityMapping) extends EntityShape:
  def emptyInstance(): Any = throw new MappingException(s"${mapping.descriptor.name}: a case class needs its constructor values")

  def instantiate(columns: Map[String, Any], owned: Map[String, Any]): Any =
    def build(d: ClassDescriptor[?], prefix: String): Any =
      val c = CaseClassShape.constructor(d)
      val args = c.parameters.map { parameter =>
        val path = prefix + parameter.name
        columns.get(path).orElse(owned.get(path)).getOrElse {
          parameter.tpe match
            case Type.Class(symbol) =>
              val embedded = Reflection.registry.bySymbol(symbol).getOrElse(throw new MappingException(s"${d.name}.$path: missing embedded descriptor"))
              build(embedded, path + ".")
            case _ => throw new MappingException(s"${d.name}.$path: missing constructor value")
        }
      }
      c.newInstance(args*)
    build(mapping.descriptor, "")

private[core] object CaseClassShape:
  def constructor(d: ClassDescriptor[?]): Constructor[?] =
    if !d.modifiers.isCase then throw new MappingException(s"${d.fullName}: a table definition needs a case class")
    d.primaryConstructor match
      case Some(c) => c.invocability match
        case Invocability.NotInvocable(reason) => throw new MappingException(s"${d.fullName}: primary constructor is not invocable ($reason)")
        case _ => c
      case None => throw new MappingException(s"${d.fullName}: missing primary constructor")
