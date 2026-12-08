package com.anjunar.scalaee.orm

/** `bytea`'s text form (1.1, WP12): `\x` and two lower-case hex digits per byte, as PostgreSQL writes it in JSON and
  * reads it from text; SQLite keeps the same text.
  */
private[orm] object Bytes:
  private val digits = "0123456789abcdef".toCharArray

  def hex(b: Array[Byte]): String =
    val out = new Array[Char](2 + 2 * b.length)
    out(0) = '\\'; out(1) = 'x'
    var i = 0
    while i < b.length do
      out(2 + 2 * i) = digits((b(i) >> 4) & 0xf)
      out(3 + 2 * i) = digits(b(i) & 0xf)
      i += 1
    new String(out)

  def parse(s: String): Array[Byte] =
    if !s.startsWith("\\x") || s.length % 2 != 0 then throw new IllegalStateException(s"not bytea's hex form: ${s.take(16)}")
    val out = new Array[Byte]((s.length - 2) / 2)
    var i = 0
    while i < out.length do
      out(i) = ((Character.digit(s.charAt(2 + 2 * i), 16) << 4) | Character.digit(s.charAt(3 + 2 * i), 16)).toByte
      i += 1
    out