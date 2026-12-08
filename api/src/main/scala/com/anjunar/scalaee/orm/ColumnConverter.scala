package com.anjunar.scalaee.orm

import com.anjunar.scalaee.reflection.TypeToken

/** The open codec SPI (1.1, WP12, A-O2): a member's type `T` stored as `C`, a type the ORM has a column for (`String`,
  * the numbers, `Boolean`, `UUID`, the date and time types, `BigDecimal`, `Array[Byte]`, `Json`). Named on the member
  * with [[Convert]]; an `object`, so that the annotation can name it.
  *
  * Both functions are total over their inputs: `None` and SQL NULL never reach them (an `Option[T]` member is nullable,
  * the converter takes its `T`). A value of `T` is treated as immutable: a session sees a change of the member, not a
  * change inside its value. Queries compare the stored form, `toColumn` of the value asked for.
  *
  * {{{
  * object SecretConverter extends ColumnConverter[String, String]:
  *   def toColumn(value: String): String  = Cipher.encrypt(value)
  *   def fromColumn(stored: String): String = Cipher.decrypt(stored)
  * }}}
  */
abstract class ColumnConverter[T, C](using val valueType: TypeToken[T], val columnType: TypeToken[C]):
  def toColumn(value: T): C
  def fromColumn(stored: C): T
