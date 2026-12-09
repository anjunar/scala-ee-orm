package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property, SetProperty}

// F-C4-6 (docs/wp6/report.md): an element's read-only index in its owned list.

/** What `AfterLoad` of a slide saw, for the tests. */
object W46Log:
  val calls = scala.collection.mutable.ArrayBuffer.empty[String]

@Table("w46_deck")
final class W46Deck extends Root:
  val name   = Property("")
  val slides = ListProperty[W46Slide]()

/** An element named `position` like the stack's: the list's own column is `position` too. */
@Table("w46_slide")
final class W46Slide extends Entity with AfterLoad:
  val title = Property("")
  @ListIndex val position = ListIndex.property()
  @Owner val deck = Property[Option[W46Deck]](None)

  def afterLoad(): Unit =
    W46Log.calls += s"${title.get}@${position.get}/${deck.get.fold(-1)(_.slides.size)}"

/** Refused: `@ListIndex` on an element of a set. */
final class BadW46Bag extends Root:
  val items = SetProperty[BadW46Item]()
final class BadW46Item extends Entity:
  @ListIndex val position = ListIndex.property()

/** Refused: a writable `@ListIndex`. */
final class BadW46Writable extends Root:
  val items = ListProperty[BadW46WItem]()
final class BadW46WItem extends Entity:
  @ListIndex val position = Property(0)