package com.anjunar.scalaee.orm.pilot.user.platform

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

/** The stand-in of the media feature's `Media`: what the user feature reads of it (another bounded context). */
final class Media extends AbstractEntity:
  @Column(length = 80) val name = Property("")
  val thumbnail = Property(Ref.empty[Media])
  /** The medium's bytes and its preview's (`Core#Media.data`, `preview_data`: `oid` under Hibernate, F-C4-1): deferred,
    * so that no load of a medium reads them (WP12b); `bytea` after the move (WP18).
    */
  val data        = Property(Deferred.of(Array.emptyByteArray))
  val previewData = Property(Option.empty[Deferred[Array[Byte]]])
