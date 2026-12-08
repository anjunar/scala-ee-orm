package com.anjunar.scalaee.orm.pilot.user

import java.time.LocalDate

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

/** The person behind an account: owned by the user, read with it (an owned to-one entity, 3.1). Its key to the user is
  * `user_id` in this table; the application keeps `info_id` in the user's table (F-UP15, A-O6). The `user` back-pointer
  * waits for `@Owner` (14.3, WP6; F-UP13).
  */
@Table("Core#UserInfo") @SchemaId("67f61d58")
final class UserInfo extends Entity:
  @SchemaId("685bcd50") @Column(length = 80) val firstName = Property("")
  @SchemaId("69ed1364") @Column(length = 80) val lastName  = Property("")
  @SchemaId("6b86ba11") val birthDate = Property(LocalDate.EPOCH)
