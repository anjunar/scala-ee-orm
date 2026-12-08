package com.anjunar.scalaee.orm.conformance

import com.anjunar.scalaee.orm.jdbc.JdbcSource

/** G2 on HotSpot (and in a native image): the slice through pgJDBC. Argument: a JDBC URL. */
object JvmMain:
  def main(args: Array[String]): Unit =
    val url    = args.headOption.getOrElse("jdbc:postgresql://127.0.0.1:54329/orm_conf?user=postgres")
    val source = new JdbcSource(url)
    try Conformance.run(source, println)
    finally source.close()
