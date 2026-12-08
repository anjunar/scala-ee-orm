package com.anjunar.scalaee.orm

/** The random bits of [[Uuid7]] on the JVM: `SecureRandom`, so that ids cannot be guessed (F7). Drawn 4 KiB at a time
  * (G3-F2): one call into the generator per 512 ids instead of one or two per id.
  */
private[orm] object RandomBits:
  private val random = new java.security.SecureRandom()
  private val buffer = java.nio.ByteBuffer.allocate(4096)
  buffer.position(buffer.limit())

  private def ensure(n: Int): Unit =
    if buffer.remaining() < n then
      random.nextBytes(buffer.array())
      buffer.clear()

  def nextLong(): Long = synchronized:
    ensure(8)
    buffer.getLong()

  def nextInt(bound: Int): Int = synchronized:
    ensure(4)
    java.lang.Integer.remainderUnsigned(buffer.getInt(), bound)
