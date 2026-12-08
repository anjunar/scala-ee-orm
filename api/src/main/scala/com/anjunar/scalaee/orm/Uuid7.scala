package com.anjunar.scalaee.orm

import java.util.UUID

/** UUID version 7 (RFC 9562 5.7): 48 bits of Unix milliseconds, then 12 bits of a counter that keeps ids of one
  * millisecond ascending (method 1 of 6.2), then 62 random bits. The same format as PostgreSQL's `uuidv7()`.
  *
  * AP0: the random bits come from `scala.util.Random`, the same on the JVM and on Scala.js. A cryptographic source
  * (`SecureRandom`, `crypto.getRandomValues`) is a phase 1 item, before ids may be guessed by nobody.
  */
object Uuid7:
  private var lastMillis = 0L
  private var counter    = 0

  def next(): UUID = synchronized:
    var now = System.currentTimeMillis()
    if now <= lastMillis then
      now = lastMillis
      counter += 1
      if counter > 0xfff then
        now += 1
        counter = 0
    else counter = scala.util.Random.nextInt(0x800)
    lastMillis = now
    val msb = (now << 16) | 0x7000L | counter.toLong
    val lsb = (scala.util.Random.nextLong() & 0x3fffffffffffffffL) | 0x8000000000000000L
    new UUID(msb, lsb)
