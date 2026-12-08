package com.anjunar.scalaee.orm

import java.util.UUID

/** UUID version 7 (RFC 9562 5.7): 48 bits of Unix milliseconds, then 12 bits of a counter that keeps ids of one
  * millisecond ascending (method 1 of 6.2), then 62 random bits. The same format as PostgreSQL's `uuidv7()`.
  *
  * The random bits come from a cryptographic source ([[RandomBits]]): `SecureRandom` on the JVM,
  * `crypto.getRandomValues` on Scala.js (F7).
  */
object Uuid7:
  private var lastMillis = 0L
  private var counter    = 0

  /** The id an entity gets while the ORM constructs it to fill it from a row (G3-F2): the row's id replaces it at once,
    * so neither the clock nor the random source is consulted.
    */
  private val placeholder = new UUID(0L, 0L)
  private val filling     = new ThreadLocal[Array[Boolean]]:
    override def initialValue(): Array[Boolean] = Array(false)

  /** Runs `body`, the construction of an entity the ORM fills from a row, without drawing ids. */
  private[orm] def whileFilling[A](body: => A): A =
    val flag = filling.get()
    val was  = flag(0)
    flag(0) = true
    try body
    finally flag(0) = was

  def next(): UUID = if filling.get()(0) then placeholder else draw()

  private def draw(): UUID = synchronized:
    var now = System.currentTimeMillis()
    if now <= lastMillis then
      now = lastMillis
      counter += 1
      if counter > 0xfff then
        now += 1
        counter = 0
    else counter = RandomBits.nextInt(0x800)
    lastMillis = now
    val msb = (now << 16) | 0x7000L | counter.toLong
    val lsb = (RandomBits.nextLong() & 0x3fffffffffffffffL) | 0x8000000000000000L
    new UUID(msb, lsb)
