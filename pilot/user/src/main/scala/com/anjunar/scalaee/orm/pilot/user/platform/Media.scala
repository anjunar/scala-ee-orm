package com.anjunar.scalaee.orm.pilot.user.platform

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

/** The stand-in of the media feature's `Media`: what the user feature reads of it (another bounded context). */
final class Media extends AbstractEntity:
  val name      = Property("")
  val thumbnail = Property(Ref.empty[Media])
