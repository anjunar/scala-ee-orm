package com.anjunar.scalaee.orm.pilot.gallery

import com.anjunar.scalaee.orm.Session

/** The media feature asks every feature whether a medium is still used before its orphan cleanup deletes it. */
final class GalleryMediaReferences:
  def references(media: Media)(using Session): Boolean = GalleryImage.referencesMedia(media)
