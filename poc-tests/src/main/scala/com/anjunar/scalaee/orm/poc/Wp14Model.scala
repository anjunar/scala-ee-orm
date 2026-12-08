package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property}

// WP14 (docs/wp14/report.md): lifecycle callbacks, as the stack's @PrePersist/@PreUpdate, @PreRemove, @PostLoad.

/** What the callbacks were called with, in order, for the tests. */
object W14Log:
  val calls = scala.collection.mutable.ArrayBuffer.empty[String]

/** A document: a key derived before each save (the stack's `nickNameKey`), a stamp, a derived member after a load. */
@Table("wp14_doc")
final class W14Doc extends Root with BeforeSave with BeforeDelete with AfterLoad:
  val title   = Property("")
  val key     = Property("")
  val stamped = Property(0)
  val parts   = ListProperty[W14Part]()
  @Transient var words = 0 // derived, no column

  def beforeSave(inserting: Boolean): Unit =
    W14Log.calls += s"doc ${if inserting then "insert" else "update"} ${title.get}"
    key.set(title.get.trim.toLowerCase); stamped.set(stamped.get + 1)
  def beforeDelete(): Unit = W14Log.calls += s"doc delete ${title.get}"
  def afterLoad(): Unit =
    words = title.get.split(' ').count(_.nonEmpty)
    W14Log.calls += s"doc load ${title.get}"

@Table("wp14_part")
final class W14Part extends Entity with BeforeSave with AfterLoad:
  val label   = Property("")
  val stamped = Property(0)

  def beforeSave(inserting: Boolean): Unit =
    W14Log.calls += s"part ${if inserting then "insert" else "update"} ${label.get}"
    stamped.set(stamped.get + 1)
  def afterLoad(): Unit = W14Log.calls += s"part load ${label.get}"

/** No callbacks: a save diffs once. */
@Table("wp14_plain")
final class W14Plain extends Root:
  val title = Property("")