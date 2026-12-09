package bad

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property}

final class Batch extends Root:
  @BatchSize(0) val parts = ListProperty[Part]()

final class Part extends Entity:
  val name = Property("")