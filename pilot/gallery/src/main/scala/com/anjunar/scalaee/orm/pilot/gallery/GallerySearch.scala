package com.anjunar.scalaee.orm.pilot.gallery

import com.anjunar.scalaee.orm.*

/** The list's search (the application's `GallerySearch` with its sort and predicate providers): the default order is
  * position, then id; `published` is set by the endpoint, never by the client; `collection` filters when given.
  */
final case class GallerySearch(collection: Option[String] = None, published: Option[Boolean] = None,
                               sort: Seq[String] = Nil):
  def query(using s: Session): Query[GalleryImage] =
    var q = s.query[GalleryImage]
    collection.map(_.trim).filter(_.nonEmpty).foreach(c => q = q.where(_.collection === c))
    published.foreach(p => q = q.where(_.published === p))
    val keys = if sort.isEmpty then Seq("position", "id") else sort
    keys.foldLeft(q) { (q, k) =>
      k match
        case "position"   => q.orderBy(_.position.asc)
        case "id"         => q.orderBy(_.id.asc)
        case "collection" => q.orderBy(_.collection.asc)
        case "title"      => q.orderBy(_.title.asc)
        case other        => throw new IllegalArgumentException(s"no sort $other")
    }
