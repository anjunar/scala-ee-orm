package com.anjunar.scalaee.orm

import com.anjunar.scalaee.reflection.ClassDescriptor

/** A foreign key the mapping gives the database (1.1, WP22, G10), as `Database.referencesTo` answers it: the column
  * `column` of `table`, a table of `root`'s aggregate, names a row of `target`; `cascade` where deleting that row
  * deletes this one (ownership, a link table's owner, `@References(…, OnDelete.Cascade)`), otherwise the delete fails
  * while this row names it. `source` is the member it comes from, for messages.
  */
final case class ForeignKey(
    root: ClassDescriptor[?],
    table: String,
    column: String,
    target: String,
    cascade: Boolean,
    tenantScoped: Boolean,
    source: String
)
