package com.anjunar.scalaee.orm

import scala.scalajs.js
import scala.scalajs.js.typedarray.Uint32Array

/** The random bits of [[Uuid7]] on Scala.js: `crypto.getRandomValues` (browsers, Node.js 19 and later), so that ids
  * cannot be guessed (F7).
  */
private[orm] object RandomBits:
  private val buffer = new Uint32Array(2)

  private def fill(): Unit = js.Dynamic.global.crypto.getRandomValues(buffer)

  def nextLong(): Long =
    fill()
    (buffer(0).toLong << 32) | (buffer(1).toLong & 0xffffffffL)

  def nextInt(bound: Int): Int =
    fill()
    (buffer(0).toLong % bound).toInt
