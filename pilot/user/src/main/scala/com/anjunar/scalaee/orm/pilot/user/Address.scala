package com.anjunar.scalaee.orm.pilot.user

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

/** The postal address of an account, owned by the user like [[UserInfo]] (F-UP13, F-UP15). */
@Table("Core#Address") @SchemaId("4b69617a")
final class Address extends Entity:
  @SchemaId("4cc6721f") @Column(length = 80) val street  = Property("")
  @SchemaId("4dc0d8d8") @Column(length = 80) val number  = Property("")
  @SchemaId("4f229be7") @Column(length = 5) val zipCode  = Property("")
  @SchemaId("4f9ebe55") @Column(length = 80) val country = Property("")
