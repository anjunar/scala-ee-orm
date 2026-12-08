package com.anjunar.scalaee.orm.pilot.user.platform

import java.time.LocalDateTime

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

// The second pilot (pilot/README.md, A-O7): the user feature of anjunar-stack on Scala EE ORM. A copy, the application
// stays as it is; original/ holds the files it comes from, user.patch the difference.

/** The stand-in of the application's `AbstractGlobalEntity`. `id` and `version` are the ORM's (`Entity`, `Root`): their
  * stable ids `0060340f` and `00917c88` sit on the class, `@SchemaIds` (1.1, WP13, A-O11, F-UP7). `created` and
  * `modified` are `LocalDateTime`s, `timestamp` as in the application (WP12, F-UP1). The database fills `created`;
  * `modified` is set by `BeforeSave`, the ORM's `@PrePersist`/`@PreUpdate` (1.1, WP14, A-O5, F-UP5).
  */
@SchemaIds(id = "0060340f", version = "00917c88")
abstract class AbstractGlobalEntity extends Root with BeforeSave:
  @SchemaId("01795adf") @Generated val created = Property(AbstractGlobalEntity.Never)
  @SchemaId("01a86e8f") val modified           = Property(AbstractGlobalEntity.Never)

  /** Before every save that writes the aggregate: `modified` in microseconds, the database's precision, as the
    * application truncates. A subclass adds its own work and calls this.
    */
  def beforeSave(inserting: Boolean): Unit =
    modified.set(LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS))

object AbstractGlobalEntity:
  /** The value of a timestamp not written yet. */
  val Never: LocalDateTime = LocalDateTime.of(1970, 1, 1, 0, 0)

