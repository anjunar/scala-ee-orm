package com.anjunar.scalaee.orm.ddl

import java.util.UUID

import com.anjunar.scalaee.orm.Database
import com.anjunar.scalaee.orm.core.Statements

/** Tables that get a space (2.1, 8.1.1, 14.6): a root's class turns `@SpaceScoped`, and the rows it has already belong
  * to one space from then on.
  */
object SpaceMigration:

  /** Backfills that place the existing rows of every table with a space in `space`: of the described roots with
    * `@SpaceScoped`, of what they own and of their link tables. The migration that adds the column uses those of its
    * tables and leaves the others out; later ones need none, so they may stay in the options.
    *
    * @param id the backfills' ids in the history, each followed by its table's name
    */
  def backfills(id: String, db: Database, space: UUID): Seq[Backfill] =
    db.spaceTables.toVector.sorted.map(t => Backfill(s"$id:$t", t, Statements.SpaceColumn, Fill.text(space.toString)))
