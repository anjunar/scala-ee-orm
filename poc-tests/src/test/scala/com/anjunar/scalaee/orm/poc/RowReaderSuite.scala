package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.core.RowReader

/** G3-F3 (docs/perf-alloc/report.md): the ORM's reading of rows gives what `Json.parse` gives. */
class RowReaderSuite extends munit.FunSuite:
  private def random(rnd: scala.util.Random, depth: Int): Json =
    rnd.nextInt(if depth > 3 then 6 else 8) match
      case 0 => Json.Null
      case 1 => if rnd.nextBoolean() then Json.True else Json.False
      case 2 => Json.Num(Seq("0", "-1", "42", "9007199254740993", "1.5", "-0.25e3", "1E-7", "123456789012")(rnd.nextInt(8)))
      case 3 | 4 =>
        Json.Str(Seq("", "a", "Grüße", "quote \" and \\ slash", "line\nbreak\ttab", "\u0001ctl", "emoji 😀",
                     "2026-12-08T09:52:13.603+01:00")(rnd.nextInt(8)))
      case 5 => Json.Num(rnd.nextLong().toString)
      case 6 => Json.Arr(Vector.fill(rnd.nextInt(40))(random(rnd, depth + 1)))
      case _ => Json.Obj(Vector.tabulate(rnd.nextInt(5))(i => s"k$i" -> random(rnd, depth + 1))*)

  test("RowReader reads what Json.parse reads, rendered compact or indented"):
    val rnd    = new scala.util.Random(11)
    val reader = new RowReader
    for _ <- 0 until 3000 do
      val v = Json.Arr(Vector.fill(rnd.nextInt(12))(random(rnd, 0)))
      for text <- Seq(v.render, " " + v.render + "\n", v.render.replace(",", " , ").replace(":", " : ")) do
        assertEquals(reader.parse(text), Json.parse(text), text)
        assertEquals(reader.elements(text), Json.parse(text).asInstanceOf[Json.Arr].elements, text)

  test("RowReader refuses text that is not JSON"):
    val reader = new RowReader
    for bad <- Seq("[1,", "[1 2]", "[\"a]", "[tru]", "[1]x", "{\"a\" 1}", "[-]", "[01]", "")
    do intercept[RuntimeException](reader.parse(bad))
    assertEquals(reader.elements("[1,\"x\"]"), Vector(Json.Num("1"), Json.Str("x"))) // usable after a failure
