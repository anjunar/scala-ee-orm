package com.anjunar.scalaee.orm.poc

import java.time.{Instant, OffsetDateTime, ZoneOffset}

import com.anjunar.scalaee.orm.core.Timestamps

/** G3-F3 (docs/perf-alloc/report.md): the ORM's reading of `timestamptz` agrees with `OffsetDateTime.parse`. */
class TimestampsSuite extends munit.FunSuite:
  test("the fast reading of timestamptz agrees with OffsetDateTime.parse, and the rest falls back to it"):
    val rnd     = new scala.util.Random(7)
    val offsets = Seq("+00:00", "+01:00", "-05:30", "+14:00", "-12:00", "+05:45", "+01:02:03")
    val fraction = "\\.(\\d+)".r
    for _ <- 0 until 20000 do
      val at   = Instant.ofEpochSecond(rnd.between(-62135596800L, 253402300799L), rnd.nextInt(1000000000).toLong)
      val text0 = OffsetDateTime.ofInstant(at, ZoneOffset.of(offsets(rnd.nextInt(offsets.size)))).toString
      // the fraction cut to 0 to 9 digits, as PostgreSQL drops trailing zeros
      val text = fraction.findFirstMatchIn(text0) match
        case None => text0
        case Some(m) =>
          val keep = rnd.nextInt(m.group(1).length + 1)
          text0.substring(0, m.start) + (if keep == 0 then "" else "." + m.group(1).take(keep)) + text0.substring(m.end)
      assertEquals(Timestamps.parse(text), OffsetDateTime.parse(text).toInstant, text)
    for t <- Seq("2026-12-08T09:52:13.603+01:00", "2024-02-29T23:59:59.999999Z", "1970-01-01T00:00:00+00:00",
                 "2026-12-08T09:52:13.1-00:30", "+12026-01-01T00:00:00Z", "0001-01-01T00:00:00Z",
                 "1969-12-31T23:59:59.999999999-18:00") do
      assertEquals(Timestamps.parse(t), OffsetDateTime.parse(t).toInstant, t)
    intercept[java.time.format.DateTimeParseException](Timestamps.parse("2023-02-29T00:00:00Z"))
