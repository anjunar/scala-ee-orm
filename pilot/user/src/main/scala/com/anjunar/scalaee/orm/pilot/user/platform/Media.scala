package com.anjunar.scalaee.orm.pilot.user.platform

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

/** The stand-in of the media feature's `Media`: what the user feature reads of it (another bounded context), in the
  * application's table `Core#Media` with its columns (WP18 moves the table's rows). `dtype` stays a plain text column
  * here: the stand-in has no variants.
  */
@Table("Core#Media")
final class Media extends AbstractEntity:
  @Column(length = 80) val name = Property("")
  @Column(length = 80) val contentType = Property("")
  @Column(length = 80) val previewContentType = Property(Option.empty[String])
  val restrictedProfileImage = Property(false)
  @Column("owner_id") val ownerId = Property(Option.empty[UUID])
  @Column("dtype") val kind = Property("Media")
  val thumbnail = Property(Ref.empty[Media])
  /** The medium's bytes and its preview's (`Core#Media.data`, `preview_data`: `oid` under Hibernate, F-C4-1): deferred,
    * so that no load of a medium reads them (WP12b); `bytea` after the move (WP18).
    */
  val data        = Property(Deferred.of(Array.emptyByteArray))
  val previewData = Property(Option.empty[Deferred[Array[Byte]]])
