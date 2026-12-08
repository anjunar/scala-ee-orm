package com.anjunar.scalaee.orm

/** The random bits of [[Uuid7]] on the JVM: `SecureRandom`, so that ids cannot be guessed (F7). */
private[orm] object RandomBits:
  private val random = new java.security.SecureRandom()

  def nextLong(): Long        = random.nextLong()
  def nextInt(bound: Int): Int = random.nextInt(bound)
