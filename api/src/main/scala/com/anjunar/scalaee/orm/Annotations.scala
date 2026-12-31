package com.anjunar.scalaee.orm

import scala.annotation.StaticAnnotation

import com.anjunar.scalaee.reflection.annotation.reflect

/** The table of a class, where the snake-case class name is not it (3.6). */
@reflect final class Table(val name: String) extends StaticAnnotation

/** A member's column, as JPA's `@Column` (3.6). `name`: where the snake-case member name (or `<member>_id` for a
  * reference) is not it; empty for that name. Since 1.1 (WP13, A-O4) its size, 0 for none:
  *   - `length`: a text member's column holds at most `length` characters, `character varying(length)`; without it
  *     `text`. PostgreSQL enforces it; SQLite stores text of any length.
  *   - `precision` and `scale`: a decimal member's column holds `precision` digits, `scale` of them after the point,
  *     `numeric(precision,scale)`; without them `numeric`. PostgreSQL rounds to the scale and refuses more digits;
  *     SQLite keeps the number's text.
  *
  * `@Column("x")` is 1.0's form, kept as a constructor of its own (binary API of 1.0).
  */
@reflect final class Column(val name: String = "", val length: Int = 0, val precision: Int = 0, val scale: Int = 0)
    extends StaticAnnotation:
  def this(name: String) = this(name, 0, 0, 0)

/** How many owners one load step serves (4.2, Q-O14): on a collection member, the same collection of up to `size`
  * owners of the session that still have it unloaded; on a root class, up to `size` references to it (`Ref.get`).
  * Without it the session's `defaultBatchSize`, 1 unless set. Hibernate's `@BatchSize`.
  */
@reflect final class BatchSize(val size: Int) extends StaticAnnotation

/** A column the database fills (a default, a generated column, a trigger): never sent, read back by the save (3.3). */
@reflect final class Generated() extends StaticAnnotation

/** A plain member whose class holds properties (3.4): its properties are columns of the owner's table, named
  * `<member>_<column>`. The member is merged into, never replaced (Property 13.6), so it is a `val`. Its class needs
  * `@reflect`.
  */
@reflect final class Embedded() extends StaticAnnotation

/** A stable id for a class's table or a member's column (9): the schema module recognises a renamed class or member by
  * it, so that a rename is a rename and not a drop and an add. Kept in the database as the table's or column's comment.
  * Once given, an id never changes; it is unique among the tables, and among the columns of one table.
  */
@reflect final class SchemaId(val id: String) extends StaticAnnotation

/** An index (9), beside those the schema module derives for foreign keys. On a member: on its column. On a class
  * (1.1, WP13, A-O4): on the columns of `members`, in that order, each a member's name or a column of the table
  * (`tenant`, an owner's column, `position`); a class may carry several. `name`: the index's, where the derived
  * `<table>_<columns>_idx` is not it.
  */
@reflect final class Index(val name: String, val members: String*) extends StaticAnnotation:
  def this() = this("")

/** A unique key (1.1, WP13, A-O4). On a member: its column. On a class: the columns of `members`, as for [[Index]]; a
  * class may carry several. On a tenant's table (8.1) the key leads with the tenant column: unique within a tenant; on a
  * space's (8.1.1) with the tenant's and the space's: unique within a space.
  * `name`: the constraint's, where the derived `<table>_<columns>_key` is not it; a [[UniqueViolation]] names it.
  */
@reflect final class Unique(val name: String = "", val members: String*) extends StaticAnnotation

/** A unique key as [[Unique]], on a tenant's table across its tenants: the columns alone, without the tenant (1.1, WP13),
  * as the application's keys on a foreign key (`purchase_id`) or a token's hash. On another table it is [[Unique]].
  */
@reflect final class UniqueAcrossTenants(val name: String = "", val members: String*) extends StaticAnnotation

/** A unique key as [[Unique]], on a space's table (8.1.1) across the spaces of its tenant: the tenant and the columns,
  * without the space (2.1), as a public address that two spaces of one tenant may not both have. On another table it is
  * [[Unique]].
  */
@reflect final class UniqueAcrossSpaces(val name: String = "", val members: String*) extends StaticAnnotation

/** The stable ids (9) of the columns a class does not declare (1.1, WP13, A-O11): its `id` and a root's `version`, which
  * the ORM's base classes hold. On the class or a class it extends; an empty id is none.
  */
@reflect final class SchemaIds(val id: String = "", val version: String = "") extends StaticAnnotation

/** A root whose aggregate belongs to a tenant (8.1): on the root class or a class it extends. Every table of the
  * aggregate gets a `tenant` column; the session's tenant is written on insert and constrains every load, save, delete
  * and query; references and ownership between tenant-scoped tables are composite foreign keys `(tenant, id)`.
  */
@reflect final class TenantScoped() extends StaticAnnotation

/** A root whose aggregate belongs to a space of its tenant (2.1, 8.1.1): the second level below [[TenantScoped]], which
  * the root, or a class it extends, has too. Every table of the aggregate gets a `space` column (`uuid`) beside `tenant`;
  * the session's space (`SessionScope.space`) is written on insert and constrains every load, save, delete and query,
  * and a session without one is refused before any SQL. Ownership and references between aggregates with a space are
  * foreign keys `(tenant, space, id)`, so that no row names one of another space. The entity has no member for it:
  * `Session.spaceOf` answers a root's, `_.space` stands for it in a query, and a session of
  * `SessionScope.everySpace(tenant)` reads across the spaces of one tenant.
  *
  * `default`: a UUID, the space the database gives a row that is written without one. No session of the ORM writes such a
  * row; a program that does not know of the spaces does, as the application's version before them does while the two take
  * turns on one database. The rows that a table has when it gets its space belong to that one too, without a backfill.
  * Empty is none: then the database refuses such a row.
  */
@reflect final class SpaceScoped(val default: String = "") extends StaticAnnotation

/** A text member whose column holds one value per locale (8.2): `jsonb`, `{"de": …, "en": …}`. A save writes the
  * session's locale's key only. A load reads (D-I3, since 1.1) the session's exact locale, then `en`, then `fallback`
  * where it names one, then the database's locales in their order, then the first language the value has in key
  * order: a value present in one language is never read as null. On a class, `fallback` is the default of its localized
  * members. `indexed`: an index per database locale on the resolved text (WP2).
  */
@reflect final class Localized(val fallback: String = "", val indexed: Boolean = false) extends StaticAnnotation:
  def this() = this("", false)

/** Single-table inheritance (3.5). On an abstract class: the base of a hierarchy whose concrete subclasses share its
  * table, told apart by the column `column`. On a concrete subclass: its value in that column, `value` (by default the
  * class's simple name). An abstract class without it is a mapped superclass: its members land in each subclass's table.
  */
@reflect final class Discriminator(val value: String = "", val column: String = "type") extends StaticAnnotation

/** The owner pointer of an owned entity (1.1, 14.3, Q-O15): a `Property[Option[O]]` of the class `O` whose collection
  * (or owned to-one member) holds this one. The ORM keeps it: `Some(owner)` from the moment the entity is added, also
  * inside `Property.batch`, `None` once it is removed, set on load and on a new aggregate's first save. It is no column
  * (the row's parent column is the foreign key), never part of a diff, and a save refuses one that points elsewhere.
  * Not on a root and never a `Ref`: references between aggregates keep no other side (3.1 rule 3).
  */
@reflect final class Owner() extends StaticAnnotation

/** The link table of a many-to-many member (1.1, WP11, A-O1), a `SetProperty[Ref[T]]` or (WP11b) a `ListProperty[Ref[T]]`: where the default names are not
  * the application's. By default the table is `<owner's table>_<member>`, the owner's column `<owner class>_id` and the
  * target's `<member>_id`; an empty argument keeps its default.
  */
@reflect final class JoinTable(val name: String = "", val ownerColumn: String = "", val targetColumn: String = "")
    extends StaticAnnotation

/** The position column of an ordered list of references (1.1, WP11b), a `ListProperty[Ref[T]]`: where it is not
  * `position`. JPA's `@OrderColumn`.
  */
@reflect final class OrderColumn(val name: String = "position") extends StaticAnnotation

/** An element's index in the owned list that holds it (1.1, F-C4-6): `@ListIndex val position = ListIndex.property()`.
  * The member is no column; the list's own `position` column is. The ORM sets it from the list when it loads the list and
  * before every save (`BeforeSave` sees it), and never writes the member's value anywhere. Declared as a
  * `ReadOnlyProperty[Int]`, the mapper and every other consumer treat it as read-only. -1 until the ORM set it. Only on a
  * class held in an owned `ListProperty`.
  */
@reflect final class ListIndex() extends StaticAnnotation

object ListIndex:
  /** The holder of a `@ListIndex` member: read-only to the application, set by the ORM. */
  def property(): com.anjunar.scalaee.property.ReadOnlyProperty[Int] = com.anjunar.scalaee.property.Property(-1)
/** A member the ORM leaves alone (1.1, WP12, A-O2): no column, never read or written by a session. JPA's
  * `@Transient`. A parameterless `def` needs none: it is derived, and the ORM ignores it (F-UP17).
  */
@reflect final class Transient() extends StaticAnnotation

/** A member kept through a converter (1.1, WP12, A-O2): the member's type `T` is stored as the converter's column type,
  * one the ORM has a column for. JPA's `@Convert(converter = …)`; `converter` is an object, e.g.
  * `@Convert(SecretConverter) val secret = Property(Option.empty[String])`. On an `Option[T]` member the converter
  * takes the `T`; `None` is SQL NULL.
  */
@reflect final class Convert(val converter: ColumnConverter[?, ?]) extends StaticAnnotation

/** A text member whose value is a JSON document (1.1, WP12): a `jsonb` column (JSON text on SQLite). Named
  * `JsonColumn`, not `Json`, so that it never shadows the JSON type of `com.anjunar.scalaee.json`. The text must
  * parse; it is read back as the database renders the document (key order and spaces may differ). A member of type
  * `com.anjunar.scalaee.json.Json` is a `jsonb` column without it; a typed value goes through a [[ColumnConverter]] to
  * `Json`.
  */
@reflect final class JsonColumn() extends StaticAnnotation

/** A member that must hold a value (3.2, 3.6; 1.1, WP19, A-O11): a `Ref` that is not empty or an `Option` that is not
  * `None`. Its column is `NOT NULL`, and `save` refuses an aggregate where it is empty with [[ValidationFailed]] before
  * any SQL. A required reference is a constraint, not another type.
  */
@reflect final class Required() extends StaticAnnotation

/** The order an owned set or a many-to-many set loads in (3.4; 1.1, WP19, A-O11), as JPA's `@OrderBy`: members of the
  * element's class (an owned set) or of the target root (a set of `Ref`s), each with `asc` (the default) or `desc`,
  * separated by commas: `@OrderBy("weekday, startTime desc")`. Ties keep the id order. Not on a list, whose order is
  * its positions.
  */
@reflect final class OrderBy(val value: String) extends StaticAnnotation

/** What a foreign key does when the row it names is deleted (1.1, WP19, D-S1). */
enum OnDelete:
  /** The delete fails with [[StillReferenced]] while a row names it. */
  case Restrict
  /** The rows that name it are deleted with it. */
  case Cascade

/** A plain id member that names an entity another aggregate owns (1.1, WP19, D-S1; the user pilot's F-UP3): a `UUID`
  * (or `Option[UUID]`) member whose column gets a foreign key to `target`'s table, with `onDelete`. The database keeps it
  * consistent; the ORM never loads through it (a `Ref` points at roots only, 3.2), and the aggregate rule stands. Keep
  * the owning root's `Ref` beside it to reach the entity.
  *
  * {{{
  * val user       = Property(Ref.empty[User])
  * @References(classOf[Credential], OnDelete.Cascade) val credential = Property(new UUID(0, 0))
  * }}}
  */
@reflect final class References(val target: Class[?], val onDelete: OnDelete = OnDelete.Restrict) extends StaticAnnotation