package com.anjunar.scalaee.orm.ddl

import com.anjunar.scalaee.json.Json
import com.anjunar.scalaee.orm.core.{ColumnDef, ConstraintDef, ConstraintKind, IndexDef, SchemaDef, TableDef}

/** The schema model as the history keeps it (14.6): the mapping's `SchemaDef` as canonical JSON (tables by name, the
  * rest in the mapping's order), and its fingerprint, SHA-256 of that text. The same text on every platform, so a
  * history written on the JVM is read on Node.js or in the browser.
  */
object Model:

  def encode(s: SchemaDef): String =
    Json.Arr(s.tables.sortBy(_.name).map(table)).render

  def decode(text: String): SchemaDef =
    SchemaDef(Json.parse(text).asInstanceOf[Json.Arr].elements.map(t => untable(t.asInstanceOf[Json.Obj])))

  def fingerprint(s: SchemaDef): String = Sha256.hex(encode(s))

  private def opt(o: Option[String]): Json = o.fold(Json.Null)(Json.Str(_))
  private def strs(xs: Vector[String]): Json = Json.Arr(xs.map(Json.Str(_)))
  private def obj(fields: (String, Json)*): Json.Obj = new Json.Obj(fields.toVector)

  private def table(t: TableDef): Json = obj(
    "name" -> Json.Str(t.name), "id" -> opt(t.id), "source" -> Json.Str(t.source),
    "columns" -> Json.Arr(t.columns.map(c => obj("name" -> Json.Str(c.name), "type" -> Json.Str(c.sqlType),
      "nullable" -> Json.Bool(c.nullable), "default" -> opt(c.default), "id" -> opt(c.id), "source" -> Json.Str(c.source)))),
    "constraints" -> Json.Arr(t.constraints.map { k =>
      val base = Vector("name" -> Json.Str(k.name), "kind" -> Json.Str(k.kind.toString),
        "columns" -> strs(k.columns), "references" -> opt(k.references), "cascade" -> Json.Bool(k.cascade),
        "deferrable" -> Json.Bool(k.deferrable), "values" -> strs(k.values), "source" -> Json.Str(k.source))
      new Json.Obj(base ++ k.expression.map("expression" -> Json.Str(_)))
    }),
    "indexes" -> Json.Arr(t.indexes.map(i => obj("name" -> Json.Str(i.name), "columns" -> strs(i.columns))))
  )

  private def s(o: Json.Obj, k: String): String = o.get(k) match
    case Some(Json.Str(v)) => v
    case other             => throw new IllegalStateException(s"the history's model: $k is $other")
  private def os(o: Json.Obj, k: String): Option[String] = o.get(k) match
    case Some(Json.Str(v)) => Some(v)
    case _                 => None
  private def b(o: Json.Obj, k: String): Boolean = o.get(k).contains(Json.Bool(true))
  private def vs(o: Json.Obj, k: String): Vector[String] = o.get(k) match
    case Some(Json.Arr(xs)) => xs.collect { case Json.Str(v) => v }
    case _                  => Vector.empty
  private def objs(o: Json.Obj, k: String): Vector[Json.Obj] = o.get(k) match
    case Some(Json.Arr(xs)) => xs.collect { case x: Json.Obj => x }
    case _                  => Vector.empty

  private def untable(t: Json.Obj): TableDef =
    TableDef(s(t, "name"), os(t, "id"),
      objs(t, "columns").map(c => ColumnDef(s(c, "name"), s(c, "type"), b(c, "nullable"), os(c, "default"), os(c, "id"), s(c, "source"))),
      objs(t, "constraints").map(k => ConstraintDef(s(k, "name"), ConstraintKind.valueOf(s(k, "kind")), vs(k, "columns"),
        os(k, "references"), b(k, "cascade"), b(k, "deferrable"), vs(k, "values"), s(k, "source"), os(k, "expression"))),
      objs(t, "indexes").map(i => IndexDef(s(i, "name"), vs(i, "columns"))),
      s(t, "source"))

/** SHA-256 (FIPS 180-4) of a text's UTF-8 bytes, as lower-case hex; written out because Scala.js has no
  * `MessageDigest`.
  */
object Sha256:
  private val k = Array[Int](
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2)

  def hex(text: String): String =
    val msg    = text.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val bitLen = msg.length.toLong * 8
    val padded = new Array[Byte](((msg.length + 9 + 63) / 64) * 64)
    System.arraycopy(msg, 0, padded, 0, msg.length)
    padded(msg.length) = 0x80.toByte
    for i <- 0 until 8 do padded(padded.length - 1 - i) = (bitLen >>> (8 * i)).toByte
    val h = Array[Int](0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19)
    val w = new Array[Int](64)
    var off = 0
    while off < padded.length do
      for t <- 0 until 16 do
        w(t) = ((padded(off + 4 * t) & 0xff) << 24) | ((padded(off + 4 * t + 1) & 0xff) << 16) |
          ((padded(off + 4 * t + 2) & 0xff) << 8) | (padded(off + 4 * t + 3) & 0xff)
      for t <- 16 until 64 do
        val s0 = Integer.rotateRight(w(t - 15), 7) ^ Integer.rotateRight(w(t - 15), 18) ^ (w(t - 15) >>> 3)
        val s1 = Integer.rotateRight(w(t - 2), 17) ^ Integer.rotateRight(w(t - 2), 19) ^ (w(t - 2) >>> 10)
        w(t) = w(t - 16) + s0 + w(t - 7) + s1
      var a = h(0); var b = h(1); var c = h(2); var d = h(3); var e = h(4); var f = h(5); var g = h(6); var hh = h(7)
      for t <- 0 until 64 do
        val s1  = Integer.rotateRight(e, 6) ^ Integer.rotateRight(e, 11) ^ Integer.rotateRight(e, 25)
        val ch  = (e & f) ^ (~e & g)
        val t1  = hh + s1 + ch + k(t) + w(t)
        val s0  = Integer.rotateRight(a, 2) ^ Integer.rotateRight(a, 13) ^ Integer.rotateRight(a, 22)
        val maj = (a & b) ^ (a & c) ^ (b & c)
        val t2  = s0 + maj
        hh = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2
      h(0) += a; h(1) += b; h(2) += c; h(3) += d; h(4) += e; h(5) += f; h(6) += g; h(7) += hh
      off += 64
    h.map(x => f"$x%08x").mkString
