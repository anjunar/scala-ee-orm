package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property, SetProperty}

// WP6 of 1.1 (14.3): owned entities that name their owner with @Owner, at two levels, in a list, a set and an owned
// to-one member.

final class Album extends Root:
  val title  = Property("")
  val tracks = ListProperty[Track]()
  val tags   = SetProperty[AlbumTag]()
  val cover  = Property[Option[Cover]](None)

final class Track extends Entity:
  @Owner val album = Property[Option[Album]](None)
  val name         = Property("")
  val credits      = ListProperty[Credit]()

final class Credit extends Entity:
  @Owner val track = Property[Option[Track]](None)
  val who          = Property("")

final class AlbumTag extends Entity:
  @Owner val album = Property[Option[Album]](None)
  val label        = Property("")

final class Cover extends Entity:
  @Owner val album = Property[Option[Album]](None)
  val url          = Property("")

// Mappings @Owner refuses (ORM007), checked by Wp6Suite and left out of ormValidate's roots

/** On a root. */
final class BadOwnerRoot extends Root:
  @Owner val album = Property[Option[Album]](None)

/** Pointing at a class that does not hold it. */
final class BadOwnerHolder extends Root:
  val items = ListProperty[BadOwnerItem]()

final class BadOwnerItem extends Entity:
  @Owner val album = Property[Option[Album]](None)

/** A reference. */
final class BadOwnerRefHolder extends Root:
  val items = ListProperty[BadOwnerRefItem]()

final class BadOwnerRefItem extends Entity:
  @Owner val holder = Property[Option[Ref[BadOwnerRefHolder]]](None)
