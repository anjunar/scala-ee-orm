package com.anjunar.scalaee.orm.pilot.user.platform

import java.time.LocalDateTime

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

// The second pilot (pilot/README.md, A-O7): the user feature of anjunar-stack on Scala EE ORM. A copy, the application
// stays as it is; original/ holds the files it comes from, user.patch the difference.

/** The stand-in of the application's `AbstractGlobalEntity`. `id` and `version` are the ORM's (`Entity`, `Root`), so
  * their stable ids `0060340f` and `00917c88` have no member to sit on (F-UP7). `created` and `modified` are
  * `LocalDateTime`s, `timestamp` as in the application (WP12, F-UP1). The database fills `created`; nothing fills
  * `modified`, so [[Saving]] does what `@PreUpdate` did (A-O5, F-UP5).
  */
abstract class AbstractGlobalEntity extends Root:
  @SchemaId("01795adf") @Generated val created = Property(AbstractGlobalEntity.Never)
  @SchemaId("01a86e8f") val modified           = Property(AbstractGlobalEntity.Never)

  /** What `@PrePersist` and `@PreUpdate` did besides the timestamps; [[Saving.save]] calls it (A-O5). */
  def beforeSave(): Unit = ()

object AbstractGlobalEntity:
  /** The value of a timestamp not written yet. */
  val Never: LocalDateTime = LocalDateTime.of(1970, 1, 1, 0, 0)

/** The lifecycle callbacks the ORM does not have yet (A-O5): every save of the pilot goes through here. */
object Saving:
  def save[T <: AbstractGlobalEntity](root: T)(using s: Session): Boolean =
    root.beforeSave()
    // Microseconds, the database's precision, as the application truncates
    root.modified.set(LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS))
    s.save(root)
