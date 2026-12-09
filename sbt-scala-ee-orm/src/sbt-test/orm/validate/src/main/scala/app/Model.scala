package app

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.ddl.{MigrationOptions, MigrationSettings}
import com.anjunar.scalaee.property.{ListProperty, Property}

final class Note extends Root:
  val title = Property("")
  val lines = ListProperty[Line]()

final class Line extends Entity:
  val text = Property("")

/** The options the application migrates with; `ormMigrationPreview` plans with them (`ormMigrationSettings`). */
object Migrations extends MigrationSettings:
  def options: MigrationOptions = MigrationOptions(approvals = Set("example"))