package com.anjunar.scalaee.orm.poc

import java.time.Instant

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property}
import com.anjunar.scalaee.reflection.annotation.reflect

// The Order slice of AP0 (docs/ARCHITECTURE.md 15, 1.2): Order with owned lines, references to Customer and Product,
// Product referencing Manufacturer. Described by Reflection's plugin through Entity's inherited @reflect.

@reflect
enum OrderStatus:
  case Open, Paid, Cancelled

@BatchSize(8)
final class Manufacturer extends Root:
  val name = Property("")

@BatchSize(8)
final class Product extends Root:
  val name         = Property("")
  val price        = Property(BigDecimal(0))
  val manufacturer = Property(Ref.empty[Manufacturer])

final class Customer extends Root:
  val name = Property("")

@Table("orders")
final class Order extends Root:
  val status   = Property(OrderStatus.Open)
  val customer = Property(Ref.empty[Customer])
  @BatchSize(16)
  val lines    = ListProperty[OrderLine]()
  val note     = Property(Option.empty[String])
  @Generated val createdAt = Property(Instant.EPOCH)

final class OrderLine extends Entity:
  val product  = Property(Ref.empty[Product])
  val quantity = Property(1)
