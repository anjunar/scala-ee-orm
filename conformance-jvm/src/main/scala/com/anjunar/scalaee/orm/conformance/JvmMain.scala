package com.anjunar.scalaee.orm.conformance

import com.anjunar.scalaee.orm.jdbc.JdbcSource
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource

/** G2 on HotSpot (and in a native image): the slice through pgJDBC, or through sqlite-jdbc for a `jdbc:sqlite:` URL
  * (14.4). Argument: a JDBC URL.
  */
object JvmMain:
  def main(args: Array[String]): Unit =
    val url = args.headOption.getOrElse("jdbc:postgresql://127.0.0.1:54329/orm_conf?user=postgres")
    if url.startsWith("jdbc:sqlite:") then
      val file = java.nio.file.Paths.get(url.stripPrefix("jdbc:sqlite:"))
      for suffix <- Seq("", "-wal", "-shm") do java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(file.toString + suffix))
      val source = new SqliteJdbcSource(url)
      try
        Conformance.run(source, println, Sqlite.dialect)
        live(LiveConformance.run(source, println, Sqlite.dialect))
      finally source.close()
    else
      val source = new JdbcSource(url)
      try
        Conformance.run(source, println)
        live(LiveConformance.run(source, println))
      finally source.close()

  private def live(program: (() => Unit) => Unit): Unit =
    val over = new java.util.concurrent.CountDownLatch(1)
    program(() => over.countDown())
    over.await()
