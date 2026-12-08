package com.anjunar.scalaee.orm.poc

import java.time.Instant

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, MapProperty, Property, SetProperty}
import com.anjunar.scalaee.reflection.annotation.reflect

// The Order slice of AP0 (docs/ARCHITECTURE.md 15, 1.2): Order with owned lines, references to Customer and Product,
// Product referencing Manufacturer. Phase 1 adds depth: a set of discounts under each line, an owned to-one shipment
// with its own list of parcels, value arrays and a jsonb map. Described by Reflection's plugin through Entity's
// inherited @reflect.

/** Counts constructions of the model's entities, so that G4 can assert that building a query constructs none. */
object Constructions:
  val count = new java.util.concurrent.atomic.AtomicLong

@reflect
enum OrderStatus:
  case Open, Paid, Cancelled

@BatchSize(8)
final class Manufacturer extends Root:
  Constructions.count.incrementAndGet()
  val name = Property("")

@BatchSize(8)
final class Product extends Root:
  Constructions.count.incrementAndGet()
  val name         = Property("")
  val price        = Property(BigDecimal(0))
  val manufacturer = Property(Ref.empty[Manufacturer])
  val tags         = SetProperty[String]()
  val attributes   = MapProperty[String, String]()

final class Customer extends Root:
  Constructions.count.incrementAndGet()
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
  Constructions.count.incrementAndGet()
  val status   = Property(OrderStatus.Open)
  val customer = Property(Ref.empty[Customer])
  @BatchSize(16)
  val lines    = ListProperty[OrderLine]()
  val note     = Property(Option.empty[String])
  @Generated val createdAt = Property(Instant.EPOCH)
  val shipment = Property(Option.empty[Shipment])   // owned to-one: read with the order (4.2)

final class OrderLine extends Entity:
  Constructions.count.incrementAndGet()
  val product  = Property(Ref.empty[Product])
  val quantity = Property(1)
  @BatchSize(32)
  val discounts = SetProperty[Discount]()           // owned, unordered, one level deeper (3.1 rule 4)

final class Discount extends Entity:
  Constructions.count.incrementAndGet()
  val code    = Property("")
  val percent = Property(0)

final class Shipment extends Entity:
  Constructions.count.incrementAndGet()
  val carrier = Property("")
  val parcels = ListProperty[Parcel]()

final class Parcel extends Entity:
  Constructions.count.incrementAndGet()
  val weight = Property(BigDecimal(0))

// Phase 3 (docs/phase3/report.md): one table in three versions of its class, for the schema module's renames by stable
// id (9). Version 2 renames a member and adds one; version 3 renames the table.

@Table("memo") @SchemaId("memo")
final class MemoV1 extends Root:
  @SchemaId("memo.text") val text = Property("")
  val stamp = Property(0)

@Table("memo") @SchemaId("memo")
final class MemoV2 extends Root:
  @SchemaId("memo.text") val body = Property("")
  val stamp = Property(0)
  @Index val extra = Property(Option.empty[String])

@Table("memo_v3") @SchemaId("memo")
final class MemoV3 extends Root:
  @SchemaId("memo.text") val body = Property("")
  val stamp = Property(0)
  @Index val extra = Property(Option.empty[String])

// The ORM DDL manager (14.6): one table in four versions of its class. Version 2 renames a member (its stable id kept),
// widens one, makes one required, drops one and adds an indexed one; version 3 adds a required member; version 4
// changes a type the manager refuses.

@Table("ddl_note") @SchemaId("note")
final class NoteV1 extends Root:
  @SchemaId("note.text") val text = Property("")
  val stamp = Property(0)
  val extra = Property(Option.empty[String])
  val gone  = Property(Option.empty[String])

@Table("ddl_note") @SchemaId("note")
final class NoteV2 extends Root:
  @SchemaId("note.text") val body = Property("")
  val stamp = Property(0L)
  val extra = Property("")
  @Index val tag = Property(Option.empty[String])

@Table("ddl_note") @SchemaId("note")
final class NoteV3 extends Root:
  @SchemaId("note.text") val body = Property("")
  val stamp = Property(0L)
  val extra = Property("")
  @Index val tag = Property(Option.empty[String])
  val level = Property(0)

@Table("ddl_note") @SchemaId("note")
final class NoteV4 extends Root:
  @SchemaId("note.text") val body = Property("")
  val stamp = Property("")
  val extra = Property("")
  @Index val tag = Property(Option.empty[String])
