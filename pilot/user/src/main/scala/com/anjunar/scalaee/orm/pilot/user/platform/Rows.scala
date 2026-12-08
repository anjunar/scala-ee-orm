package com.anjunar.scalaee.orm.pilot.user.platform

import java.util.UUID

import com.anjunar.scalaee.json.Json

/** Reading the rows of `Session.rows` (7.3), which come as JSON objects: what the pilot's `sql"…"` statements need where
  * the query language has no form for the application's JPQL (A-O8, F-UP9).
  */
object Rows:
  def long(row: Json.Obj, name: String): Long = row.get(name) match
    case Some(Json.Num(n)) => n.toLong
    case other             => throw new IllegalStateException(s"$name: expected a number, got $other")

  def uuid(row: Json.Obj, name: String): UUID = row.get(name) match
    case Some(Json.Str(s)) => UUID.fromString(s)
    case other             => throw new IllegalStateException(s"$name: expected a uuid, got $other")

  def text(row: Json.Obj, name: String): String = row.get(name) match
    case Some(Json.Str(s)) => s
    case other             => throw new IllegalStateException(s"$name: expected a text, got $other")

  def int(row: Json.Obj, name: String): Int = long(row, name).toInt
