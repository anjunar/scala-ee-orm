package app

import com.anjunar.scalaee.orm.{Root, Unique}
import com.anjunar.scalaee.property.Property

@Unique("uq_tag_slug", "slug")
final class Tag extends Root:
  val slug = Property("")
