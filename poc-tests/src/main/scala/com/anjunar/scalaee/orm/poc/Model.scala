package com.anjunar.scalaee.orm.poc

import java.time.Instant

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, MapProperty, Property, SetProperty}
import com.anjunar.scalaee.reflection.annotation.reflect

// The Order slice of AP0 (docs/ARCHITECTURE.md 15, 1.2): Order with owned lines, references to Customer and Product,
// Product referencing Manufacturer. Phase 1 adds depth: a set of discounts under each line, an owned to-one shipment
// with its own list of parcels, value arrays and a jsonb map. Described by Reflection's plugin through Entity's
// inherited @reflect.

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
  val tags         = SetProperty[String]()
  val attributes   = MapProperty[String, String]()

final class Customer extends Root:
  val name = Property("")
  val phones = ListProperty[String]()
  @Embedded val address = Address()                // its columns, prefixed: address_street, … (3.4)

@reflect
final class Address:
  val street = Property("")
  val city   = Property("")
  val zip    = Property(Option.empty[String])

@Table("orders")
final class Order extends Root:
  val status   = Property(OrderStatus.Open)
  val customer = Property(Ref.empty[Customer])
  @BatchSize(16)
  val lines    = ListProperty[OrderLine]()
  val note     = Property(Option.empty[String])
  @Generated val createdAt = Property(Instant.EPOCH)
  val shipment = Property(Option.empty[Shipment])   // owned to-one: read with the order (4.2)

final class OrderLine extends Entity:
  val product  = Property(Ref.empty[Product])
  val quantity = Property(1)
  @BatchSize(32)
  val discounts = SetProperty[Discount]()           // owned, unordered, one level deeper (3.1 rule 4)

final class Discount extends Entity:
  val code    = Property("")
  val percent = Property(0)

final class Shipment extends Entity:
  val carrier = Property("")
  val parcels = ListProperty[Parcel]()

final class Parcel extends Entity:
  val weight = Property(BigDecimal(0))
