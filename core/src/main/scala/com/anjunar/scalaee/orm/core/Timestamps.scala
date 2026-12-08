package com.anjunar.scalaee.orm.core

import java.time.Instant

/** `timestamptz` as PostgreSQL writes it in JSON (`2026-12-08T09:52:13.603+01:00`), read without the formatter of
  * `OffsetDateTime.parse`, which allocates a map and a parsed state per value (G3-F3, docs/perf-alloc/report.md). The
  * shape `yyyy-MM-ddTHH:mm:ss[.f{1,9}](Z|±HH:mm[:ss])` with a four-digit year is read here; anything else, and any
  * field out of range, goes to `OffsetDateTime.parse`, so that both readings agree wherever this one answers.
  */
private[orm] object Timestamps:
  def parse(s: String): Instant =
    val i = fast(s)
    if i != null then i else java.time.OffsetDateTime.parse(s).toInstant

  private def digits(s: String, from: Int, n: Int): Int =
    var v = 0
    var i = from
    while i < from + n do
      val c = s.charAt(i) - '0'
      if c < 0 || c > 9 then return -1
      v = v * 10 + c
      i += 1
    v

  /** Days from 1970-01-01 to a proleptic Gregorian date (H. Hinnant's `days_from_civil`). */
  private def epochDay(y0: Int, m: Int, d: Int): Long =
    val y   = if m <= 2 then y0 - 1 else y0
    val era = (if y >= 0 then y else y - 399) / 400
    val yoe = y - era * 400
    val doy = (153 * (if m > 2 then m - 3 else m + 9) + 2) / 5 + d - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    era.toLong * 146097 + doe - 719468

  private def daysIn(y: Int, m: Int): Int = m match
    case 2                => if (y % 4 == 0 && y % 100 != 0) || y % 400 == 0 then 29 else 28
    case 4 | 6 | 9 | 11   => 30
    case _                => 31

  private def fast(s: String): Instant | Null =
    val len = s.length
    if len < 20 || s.charAt(4) != '-' || s.charAt(7) != '-' || s.charAt(10) != 'T' || s.charAt(13) != ':' || s.charAt(16) != ':' then
      return null
    val y = digits(s, 0, 4); val mo = digits(s, 5, 2); val d = digits(s, 8, 2)
    val h = digits(s, 11, 2); val mi = digits(s, 14, 2); val se = digits(s, 17, 2)
    if y < 0 || mo < 1 || mo > 12 || d < 1 || h < 0 || h > 23 || mi < 0 || mi > 59 || se < 0 || se > 59 then return null
    if d > daysIn(y, mo) then return null
    var p     = 19
    var nanos = 0
    if p < len && s.charAt(p) == '.' then
      p += 1
      val start = p
      while p < len && s.charAt(p) >= '0' && s.charAt(p) <= '9' do
        if p - start < 9 then nanos = nanos * 10 + (s.charAt(p) - '0')
        p += 1
      val n = p - start
      if n == 0 || n > 9 then return null
      var k = n
      while k < 9 do { nanos *= 10; k += 1 }
    if p >= len then return null
    var offset = 0
    s.charAt(p) match
      case 'Z' =>
        if p + 1 != len then return null
      case sign @ ('+' | '-') =>
        val rest = len - p - 1
        if rest != 5 && rest != 8 then return null
        val oh = digits(s, p + 1, 2)
        val om = if s.charAt(p + 3) != ':' then -1 else digits(s, p + 4, 2)
        val os = if rest == 8 then (if s.charAt(p + 6) != ':' then -1 else digits(s, p + 7, 2)) else 0
        if oh < 0 || oh > 18 || om < 0 || om > 59 || os < 0 || os > 59 then return null
        offset = oh * 3600 + om * 60 + os
        if offset > 18 * 3600 then return null
        if sign == '-' then offset = -offset
      case _ => return null
    val seconds = epochDay(y, mo, d) * 86400L + h * 3600L + mi * 60L + se - offset
    Instant.ofEpochSecond(seconds, nanos)
