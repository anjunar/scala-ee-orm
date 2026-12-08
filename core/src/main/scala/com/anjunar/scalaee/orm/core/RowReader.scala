package com.anjunar.scalaee.orm.core

import com.anjunar.scalaee.json.Json

/** Reads the JSON rows PostgreSQL returns into the same values `Json.parse` gives (G3-F3, docs/perf-alloc/report.md),
  * with less garbage: an array's elements are gathered on a stack the reader keeps between rows and copied once into a
  * vector of their exact size, where `Json.parse` fills a vector builder of 32 slots per array. One reader per session,
  * which is confined to one thread (4.1). The text is the database's: well-formed JSON is assumed, and anything else
  * fails with an `IllegalStateException` naming the position.
  */
private[orm] final class RowReader:
  private var text  = ""
  private var pos   = 0
  private var stack = new Array[AnyRef](64)
  private var top   = 0

  /** The elements of the array `row`. */
  def elements(row: String): Vector[Json] = parse(row) match
    case Json.Arr(xs) => xs
    case other        => throw new IllegalStateException(s"a row is not a JSON array: ${other.toString.take(80)}")

  /** The value `row`. */
  def parse(row: String): Json =
    text = row
    pos = 0
    top = 0
    skipWs()
    val v = value(0)
    skipWs()
    if pos != text.length then fail("trailing characters")
    text = ""
    v

  private def fail(what: String): Nothing =
    throw new IllegalStateException(s"[scala-ee-orm] a row the database returned is not JSON as expected: $what at $pos")

  private def skipWs(): Unit =
    while pos < text.length && { val c = text.charAt(pos); c == ' ' || c == '\n' || c == '\r' || c == '\t' } do pos += 1

  private def push(x: AnyRef): Unit =
    if top == stack.length then stack = java.util.Arrays.copyOf(stack, stack.length * 2)
    stack(top) = x
    top += 1

  private def value(depth: Int): Json =
    if depth > 512 then fail("nesting too deep")
    if pos >= text.length then fail("unexpected end")
    text.charAt(pos) match
      case '[' => arr(depth + 1)
      case '{' => obj(depth + 1)
      case '"' => Json.Str(string())
      case 't' => literal("true", Json.True)
      case 'f' => literal("false", Json.False)
      case 'n' => literal("null", Json.Null)
      case _   => number()

  private def literal(word: String, v: Json): Json =
    if !text.startsWith(word, pos) then fail("an invalid literal")
    pos += word.length
    v

  private def arr(depth: Int): Json =
    pos += 1
    skipWs()
    if pos < text.length && text.charAt(pos) == ']' then
      pos += 1
      return Json.Arr.empty
    val from = top
    var more = true
    while more do
      skipWs()
      push(value(depth))
      skipWs()
      if pos >= text.length then fail("an unterminated array")
      text.charAt(pos) match
        case ',' => pos += 1
        case ']' => pos += 1; more = false
        case _   => fail("expected ',' or ']'")
    val n = top - from
    val a = new Array[AnyRef](n)
    System.arraycopy(stack, from, a, 0, n)
    java.util.Arrays.fill(stack, from, top, null)
    top = from
    Json.Arr(Vector.from(scala.collection.immutable.ArraySeq.unsafeWrapArray(a)).asInstanceOf[Vector[Json]])

  private def obj(depth: Int): Json =
    pos += 1
    skipWs()
    if pos < text.length && text.charAt(pos) == '}' then
      pos += 1
      return new Json.Obj(Vector.empty)
    val b    = Vector.newBuilder[(String, Json)]
    var more = true
    while more do
      skipWs()
      if pos >= text.length || text.charAt(pos) != '"' then fail("expected a field name")
      val name = string()
      skipWs()
      if pos >= text.length || text.charAt(pos) != ':' then fail("expected ':'")
      pos += 1
      skipWs()
      b += name -> value(depth)
      skipWs()
      if pos >= text.length then fail("an unterminated object")
      text.charAt(pos) match
        case ',' => pos += 1
        case '}' => pos += 1; more = false
        case _   => fail("expected ',' or '}'")
    new Json.Obj(b.result())

  private def string(): String =
    pos += 1
    val start = pos
    while pos < text.length && { val c = text.charAt(pos); c != '"' && c != '\\' } do pos += 1
    if pos < text.length && text.charAt(pos) == '"' then
      val s = text.substring(start, pos)
      pos += 1
      return s
    val b = new java.lang.StringBuilder(pos - start + 16)
    b.append(text, start, pos)
    while true do
      if pos >= text.length then fail("an unterminated string")
      val c = text.charAt(pos)
      if c == '"' then
        pos += 1
        return b.toString
      else if c == '\\' then
        pos += 1
        if pos >= text.length then fail("an unterminated escape")
        text.charAt(pos) match
          case '"'  => b.append('"')
          case '\\' => b.append('\\')
          case '/'  => b.append('/')
          case 'b'  => b.append('\b')
          case 'f'  => b.append('\f')
          case 'n'  => b.append('\n')
          case 'r'  => b.append('\r')
          case 't'  => b.append('\t')
          case 'u' =>
            if pos + 4 >= text.length then fail("a short \\u escape")
            b.append(Integer.parseInt(text.substring(pos + 1, pos + 5), 16).toChar)
            pos += 4
          case _ => fail("an invalid escape")
        pos += 1
      else
        b.append(c)
        pos += 1
    "" // not reached

  private def number(): Json =
    val start = pos
    if pos < text.length && text.charAt(pos) == '-' then pos += 1
    while pos < text.length && {
        val c = text.charAt(pos); (c >= '0' && c <= '9') || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-'
      }
    do pos += 1
    if pos == start then fail("unexpected character")
    Json.Num(text.substring(start, pos)) // checks the lexeme against RFC 8259's grammar
