package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property}

// Phase 5 (docs/phase5/report.md): tenants (8.1), localized text (8.2) and single-table inheritance (3.5).

/** A mapped superclass of tenant-scoped roots: no @Discriminator, so its members land in each subclass's table. */
@TenantScoped
abstract class TenantRoot extends Root:
  val createdBy = Property("")

final class Writer extends TenantRoot:
  val name = Property("")

final class Note extends TenantRoot:
  val title  = Property("")
  val author = Property(Ref.empty[Writer])        // between two tenant tables: (tenant, author_id) -> (tenant, id)
  val items  = ListProperty[NoteItem]()

final class NoteItem extends Entity:
  val text = Property("")

final class Article extends Root:
  @Localized val title   = Property("")
  @Localized val summary = Property(Option.empty[String])
  val slug               = Property("")

/** A root hierarchy: one table `shape`, told apart by `kind`; the marks are the base's, so every shape has them. */
@Discriminator(column = "kind")
abstract class Shape extends Root:
  val label = Property("")
  val marks = ListProperty[Mark]()

final class Circle extends Shape:                // discriminator value "Circle", the simple name
  val radius = Property(0.0)

@Discriminator("sq")
final class Square extends Shape:
  val side   = Property(0.0)
  val filled = Property(false)

final class Mark extends Entity:
  val note = Property("")

/** An owned hierarchy: a form's fields of several kinds in one table. */
final class Form extends Root:
  val name   = Property("")
  val fields = ListProperty[Field]()
  val main   = Property(Ref.empty[Shape])                     // a reference to a hierarchy's base

@Table("form_field") @Discriminator(column = "field_type")
abstract class Field extends Entity:
  @Localized val label = Property("")

@Discriminator("text")
final class TextField extends Field:
  val value = Property(Option.empty[String])

@Discriminator("flag")
final class FlagField extends Field:
  val checked = Property(false)
  val circle  = Property(Ref.empty[Circle])       // a reference to a variant
