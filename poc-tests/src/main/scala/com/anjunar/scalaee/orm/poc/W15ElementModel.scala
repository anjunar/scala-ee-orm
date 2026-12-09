package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property, SetProperty}

// WP15 step 4 (docs/wp15/report.md, D-S5, F-UP12): statements over the elements of an owned collection.

/** An account with an owned set of addresses and an owned list of entries, as the user pilot's `User` and `EMail`. */
@Table("w15e_account")
final class W15EAccount extends Root:
  val name    = Property("")
  val emails  = SetProperty[W15EMail]()
  val entries = ListProperty[W15EEntry]()

@Table("w15e_email")
final class W15EMail extends Entity:
  val value    = Property("")
  val verified = Property(false)
  val hits     = Property(0)

@Table("w15e_entry")
final class W15EEntry extends Entity:
  val label = Property("")
  val qty   = Property(0)