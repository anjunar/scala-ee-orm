package com.anjunar.scalaee.orm.conformance

import scala.scalajs.js

import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.node.NodeSqliteSource

/** G2 on Node.js linked to plain JavaScript (14.4, 14.5 point 5): the slice through `node:sqlite`, whose API is
  * synchronous, so the direct-style `Session` runs without JSPI. Argument: a database file, created anew.
  */
object JsMain:
  def main(args: Array[String]): Unit =
    val path = args.headOption.getOrElse("orm_conf_node.db")
    val fs   = js.Dynamic.global.require("node:fs")
    for suffix <- Seq("", "-wal", "-shm") do fs.rmSync(path + suffix, js.Dynamic.literal(force = true))
    val source = new NodeSqliteSource(path)
    try Conformance.run(source, println, Sqlite.dialect)
    finally source.close()
