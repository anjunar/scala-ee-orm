package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property, SetProperty}

// WP15's query-language gaps (docs/wp15/report.md, D-S5): functions, value arrays, groups, fragments.

/** An item with optional text, a number, a set and a list of values (array columns, 3.4). */
@Table("wp15q_item")
final class W15QItem extends Root:
  val name   = Property("")
  val note   = Property(Option.empty[String])
  val qty    = Property(0)
  val amount = Property(BigDecimal(0))
  val tags   = SetProperty[String]()
  val scores = ListProperty[Int]()