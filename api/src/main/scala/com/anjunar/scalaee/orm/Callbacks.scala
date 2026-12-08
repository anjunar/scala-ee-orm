package com.anjunar.scalaee.orm

import com.anjunar.scalaee.reflection.annotation.reflect

// Lifecycle callbacks (1.1, WP14, A-O5, D-S3): traits an entity mixes in, one method each, called by the session. They
// replace JPA's @PrePersist/@PreUpdate, @PreRemove and @PostLoad; typed and opt-in, found without an annotation lookup.

/** Called before a save writes the entity (docs/ARCHITECTURE.md 4.3): on each owned entity the save inserts or changes,
  * then on the root, last, whenever the save writes anything of its aggregate (the root's version moves with any part),
  * so the root sees its parts as they will be written. `inserting`: the entity is new to the database. Called before
  * validation (8.3) and before the diff that is written, so what it sets is validated and saved; an entity it changes
  * that the save would not have written gets no call of its own. An unchanged aggregate gets no call. Not on bulk
  * statements (`update`, `deleteWhere`).
  */
@reflect
trait BeforeSave:
  def beforeSave(inserting: Boolean): Unit

/** Called on a root before `Session.delete` sends its statement. Its owned entities go with it by `ON DELETE CASCADE`
  * and get no call: the root's callback walks them where it must, loading what it needs. Not on `deleteWhere`.
  */
@reflect
trait BeforeDelete:
  def beforeDelete(): Unit

/** Called on a root or an owned entity after the session filled it from a row: a load, a query, a collection loaded on
  * access, a refresh; also in a read-only session. After the snapshot, so a column it sets is a change the next save
  * writes; for derived state that is no column (`@Transient` in JPA) it is not. It must not touch a collection that is
  * not loaded.
  */
@reflect
trait AfterLoad:
  def afterLoad(): Unit