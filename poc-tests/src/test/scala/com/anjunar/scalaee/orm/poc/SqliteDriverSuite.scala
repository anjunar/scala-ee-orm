package com.anjunar.scalaee.orm.poc

import java.net.{URL, URLClassLoader}
import java.nio.file.{Files, Path}
import java.sql.DriverManager
import java.util.Properties

import com.anjunar.scalaee.orm.spi.{ConnectionSource, SqlFailure}
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource

/** SQLite's driver in a second class loader of one JVM, as two modules' suites in one sbt or two applications in one
  * server have it. `DriverManager` looks for drivers once, for the first class loader that asks, and offers the second
  * none ("No suitable driver"); `SqliteJdbcSource` does not ask it for a SQLite URL. No server.
  */
class SqliteDriverSuite extends munit.FunSuite:

  /** The source's and the driver's classes once more; everything else, the SPI among it, is this loader's. */
  private final class Second(urls: Array[URL], parent: ClassLoader) extends URLClassLoader(urls, parent):
    override def loadClass(name: String, resolve: Boolean): Class[?] =
      if !name.startsWith("org.sqlite.") && !name.startsWith("com.anjunar.scalaee.orm.sqlite.jdbc.") then super.loadClass(name, resolve)
      else getClassLoadingLock(name).synchronized { val c = findLoadedClass(name); if c != null then c else findClass(name) }

  private def withFile[A](body: Path => A): A =
    val dir = Files.createTempDirectory("orm-sqlite-driver-")
    try body(dir.resolve("driver.db"))
    finally
      Files.list(dir).forEach(Files.delete(_))
      Files.delete(dir)

  test("the first connection in a second class loader"):
    withFile: file =>
      assert(DriverManager.getDrivers.hasMoreElements) // it has looked for its drivers now, and does so once
      val ours   = Seq(classOf[SqliteJdbcSource], classOf[org.sqlite.JDBC])
      val loader = Second(ours.map(_.getProtectionDomain.getCodeSource.getLocation).toArray, getClass.getClassLoader)
      try
        val theirs = loader.loadClass(classOf[SqliteJdbcSource].getName)
        assertNotEquals(theirs, classOf[SqliteJdbcSource]: Class[?])
        val source = theirs
          .getConstructor(classOf[String], classOf[Properties], classOf[Int])
          .newInstance("jdbc:sqlite:" + file, new Properties, 4)
          .asInstanceOf[ConnectionSource]
        try
          val c = source.lease()
          try assertEquals(c.query("pragma foreign_keys", Nil), Vector[String | Null]("1")) // the source's own settings
          finally c.release(false)
        finally source.close()
      finally loader.close()

  test("a URL of another kind is DriverManager's, and its failure stands"):
    val failure = intercept[SqlFailure](new SqliteJdbcSource("jdbc:nobody:x").lease())
    assert(failure.getMessage.contains("No suitable driver"), failure.getMessage)
