package com.anjunar.stack.gallery

import com.anjunar.stack.platform.hibernate.search.AbstractSearch
import jakarta.ws.rs.QueryParam
import com.anjunar.stack.platform.hibernate.search.annotations.RestSort
import java.util
import com.anjunar.stack.platform.hibernate.search.annotations.RestPredicate
import com.anjunar.stack.platform.hibernate.search.SortProvider
import com.anjunar.stack.platform.hibernate.search.Context
import jakarta.persistence.criteria.Order
import com.anjunar.stack.platform.hibernate.search.DefaultSortProvider
import com.anjunar.stack.platform.hibernate.search.PredicateProvider
import jakarta.enterprise.context.ApplicationScoped
import jakarta.json.bind.annotation.JsonbProperty
import java.lang.{Boolean as JavaBoolean}

class GallerySearch extends AbstractSearch {
  @QueryParam("sort")
  @JsonbProperty
  @RestSort(classOf[GallerySearch.DefaultSort])
  override val sort: util.List[String] = new util.ArrayList[String]()

  // Assigned by the endpoint; clients cannot opt into unpublished entities.
  @JsonbProperty
  @RestPredicate(classOf[GallerySearch.PublishedPredicate])
  var published: JavaBoolean = null

  @QueryParam("collection")
  @JsonbProperty
  @RestPredicate(classOf[GallerySearch.FilterPredicate])
  var collection: String = null
}

object GallerySearch {
  @ApplicationScoped
  class DefaultSort extends SortProvider[AbstractSearch, GalleryImage] {
    override def sort(context: Context[AbstractSearch, GalleryImage]): util.List[Order] = {
      val requested = context.value.sort
      val values =
        if (requested.isEmpty)
          util.List.of("position", "id")
        else
          requested
      new DefaultSortProvider[GalleryImage]().sort(context.copy(value = values))
    }
  }

  @ApplicationScoped
  class PublishedPredicate extends PredicateProvider[JavaBoolean, GalleryImage] {
    override def build(context: Context[JavaBoolean, GalleryImage]): Unit = {
      val parameter = context.builder.parameter(classOf[JavaBoolean], context.name)
      context.parameters.put(context.name, context.value)
      context.predicates.add(context.builder.equal(context.root.get(GalleryImage.schema.published), parameter))
    }
  }

  @ApplicationScoped
  class FilterPredicate extends PredicateProvider[String, GalleryImage] {
    override def build(context: Context[String, GalleryImage]): Unit = Option(context.value)
      .map(_.trim)
      .filter(_.nonEmpty)
      .foreach { value =>
        val parameter = context.builder.parameter(classOf[String], context.name)
        context.parameters.put(context.name, value)
        context.predicates.add(context.builder.equal(context.root.get(GalleryImage.schema.collection), parameter))
      }
  }
}
