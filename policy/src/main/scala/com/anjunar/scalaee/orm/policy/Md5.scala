package com.anjunar.scalaee.orm.policy

import java.util.UUID

/** MD5 (RFC 1321) and the name-based UUID of RFC 4122 version 3 built on it, as `UUID.nameUUIDFromBytes` on the JVM,
  * written out so that it is the same on Scala.js, which has no `MessageDigest`. Used for row ids, not for security.
  */
private[policy] object Md5:
  private val S = Array(
    7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
    5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
    4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
    6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21)

  // floor(abs(sin(i + 1)) * 2^32), written out: a platform's sin need not round alike
  private val K: Array[Int] = Array(
    0xd76aa478, 0xe8c7b756, 0x242070db, 0xc1bdceee, 0xf57c0faf, 0x4787c62a, 0xa8304613, 0xfd469501,
    0x698098d8, 0x8b44f7af, 0xffff5bb1, 0x895cd7be, 0x6b901122, 0xfd987193, 0xa679438e, 0x49b40821,
    0xf61e2562, 0xc040b340, 0x265e5a51, 0xe9b6c7aa, 0xd62f105d, 0x02441453, 0xd8a1e681, 0xe7d3fbc8,
    0x21e1cde6, 0xc33707d6, 0xf4d50d87, 0x455a14ed, 0xa9e3e905, 0xfcefa3f8, 0x676f02d9, 0x8d2a4c8a,
    0xfffa3942, 0x8771f681, 0x6d9d6122, 0xfde5380c, 0xa4beea44, 0x4bdecfa9, 0xf6bb4b60, 0xbebfbc70,
    0x289b7ec6, 0xeaa127fa, 0xd4ef3085, 0x04881d05, 0xd9d4d039, 0xe6db99e5, 0x1fa27cf8, 0xc4ac5665,
    0xf4292244, 0x432aff97, 0xab9423a7, 0xfc93a039, 0x655b59c3, 0x8f0ccc92, 0xffeff47d, 0x85845dd1,
    0x6fa87e4f, 0xfe2ce6e0, 0xa3014314, 0x4e0811a1, 0xf7537e82, 0xbd3af235, 0x2ad7d2bb, 0xeb86d391)

  def digest(message: Array[Byte]): Array[Byte] =
    val bitLength = message.length.toLong * 8
    val padded    = ((message.length + 8) / 64 + 1) * 64
    val m         = new Array[Byte](padded)
    System.arraycopy(message, 0, m, 0, message.length)
    m(message.length) = 0x80.toByte
    for i <- 0 until 8 do m(padded - 8 + i) = (bitLength >>> (8 * i)).toByte
    var a0 = 0x67452301
    var b0 = 0xefcdab89
    var c0 = 0x98badcfe
    var d0 = 0x10325476
    val w  = new Array[Int](16)
    var chunk = 0
    while chunk < padded do
      for j <- 0 until 16 do
        val o = chunk + 4 * j
        w(j) = (m(o) & 0xff) | ((m(o + 1) & 0xff) << 8) | ((m(o + 2) & 0xff) << 16) | ((m(o + 3) & 0xff) << 24)
      var a = a0; var b = b0; var c = c0; var d = d0
      for i <- 0 until 64 do
        var f = 0; var g = 0
        if i < 16 then { f = (b & c) | (~b & d); g = i }
        else if i < 32 then { f = (d & b) | (~d & c); g = (5 * i + 1) % 16 }
        else if i < 48 then { f = b ^ c ^ d; g = (3 * i + 5) % 16 }
        else { f = c ^ (b | ~d); g = (7 * i) % 16 }
        val t = d
        d = c
        c = b
        b = b + Integer.rotateLeft(a + f + K(i) + w(g), S(i))
        a = t
      a0 += a; b0 += b; c0 += c; d0 += d
      chunk += 64
    val out = new Array[Byte](16)
    for (v, k) <- Seq(a0, b0, c0, d0).zipWithIndex; i <- 0 until 4 do out(4 * k + i) = (v >>> (8 * i)).toByte
    out

  /** The version 3 UUID of `name`, as `java.util.UUID.nameUUIDFromBytes`. */
  def nameUuid(name: Array[Byte]): UUID =
    val h = digest(name)
    h(6) = ((h(6) & 0x0f) | 0x30).toByte
    h(8) = ((h(8) & 0x3f) | 0x80).toByte
    var msb = 0L
    var lsb = 0L
    for i <- 0 until 8 do msb = (msb << 8) | (h(i) & 0xff)
    for i <- 8 until 16 do lsb = (lsb << 8) | (h(i) & 0xff)
    new UUID(msb, lsb)
