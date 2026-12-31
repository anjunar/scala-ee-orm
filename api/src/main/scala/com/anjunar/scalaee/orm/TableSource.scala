package com.anjunar.scalaee.orm

import com.anjunar.scalaee.reflection.{ClassDescriptor, ObjectDescriptor, Reflection, SymbolId}
import com.anjunar.scalaee.reflection.annotation.reflect

/** Mapping options for a constructor member, relative to the table's model. */
final case class ColumnDefinition(
    path: Vector[String],
    name: Option[String] = None,
    length: Option[Int] = None,
    references: Option[SymbolId] = None,
    position: String = "",
    localized: Boolean = false,
    localeFallback: Option[String] = None,
    localeIndexed: Boolean = false
)

final case class IndexDefinition(paths: Vector[Vector[String]], unique: Boolean = false, name: String = "", position: String = "")

/** A concrete case-class variant of a `sealed` single-table hierarchy. */
final case class VariantDefinition(
    model: ClassDescriptor[?],
    discriminatorValue: Option[String] = None,
    columns: Vector[ColumnDefinition] = Vector.empty,
    position: String = ""
)

/** A declarative SQL CHECK constraint derived from a model rule. `render` receives a function from member path to its
  * quoted SQL column name in the table.
  */
final case class CheckDefinition(
    name: String,
    paths: Vector[Vector[String]],
    render: (Vector[String] => String) => String,
    position: String = ""
)

/** A declarative mapping of a case-class aggregate, discovered in the same Reflection registry as classic roots. */
@reflect trait TableSource:
  def tableName: String
  def model: ClassDescriptor[?]
  def keyField: String = "id"
  def versionField: String = "version"
  def isTenantScoped: Boolean = false
  /** Whether the aggregate belongs to a space of its tenant, as `@SpaceScoped` (2.1, 8.1.1); only with `isTenantScoped`. */
  def isSpaceScoped: Boolean = false
  def discriminatorColumn: Option[String] = None
  def variants: Vector[VariantDefinition] = Vector.empty
  def columnDefinitions: Vector[ColumnDefinition]
  def indexDefinitions: Vector[IndexDefinition]
  def checkDefinitions: Vector[CheckDefinition] = Vector.empty
  def validate(value: Any): Vector[Violation] = Vector.empty

object TableSource:
  def discovered: Vector[TableSource] =
    Reflection.registry.subtypesOf[TableSource].collect {
      case descriptor: ObjectDescriptor[?] => descriptor.instance.asInstanceOf[TableSource]
    }.toVector
