package com.anjunar.scalaee.orm.poc

import java.net.URLClassLoader
import java.sql.{Driver, DriverManager}
import java.util.Properties

import com.anjunar.scalaee.orm.jdbc.JdbcSource

/** The stack's driver finding (1.1): two modules' lab suites in one sbt JVM. pgJDBC registered with `DriverManager` from another class loader is
  * not offered to the ORM's classes ("No suitable driver"); `JdbcSource` then finds the driver through `ServiceLoader`,
  * and `JdbcSource.byDriver` needs no `DriverManager` at all.
  */
class DriverLoaderSuite extends LabSuite:

  private def one(s: JdbcSource): String =
    val c = s.lease()
    try c.query("select current_setting('plan_cache_mode')", Nil).head.nn
    finally
      c.release(false)
      s.close()

  /** pgJDBC once more, in a class loader of its own beside this one, as another module's test loader has it. */
  private def isolated(): (URLClassLoader, Driver) =
    val jar = classOf[org.postgresql.Driver].getProtectionDomain.getCodeSource.getLocation
    val cl  = new URLClassLoader(Array(jar), ClassLoader.getPlatformClassLoader)
    (cl, Class.forName("org.postgresql.Driver", true, cl).getDeclaredConstructor().newInstance().asInstanceOf[Driver])

  test("byDriver: a driver of another class loader, its connect, the plan setting"):
    val (cl, driver) = isolated()
    try
      assertNotEquals(driver.getClass, classOf[org.postgresql.Driver])
      assertEquals(one(JdbcSource.byDriver(driver, url)), "force_generic_plan")
    finally cl.close()

  test("byUrl: with pgJDBC registered only from another class loader, ServiceLoader finds this loader's driver"):
    val (cl, _) = isolated() // its static initializer registered it with DriverManager
    val ours = org.postgresql.Driver.isRegistered()
    if ours then org.postgresql.Driver.deregister()
    try
      // DriverManager now offers no driver to this class loader: the failure the stack saw
      val refused = intercept[java.sql.SQLException](DriverManager.getConnection(url, new Properties))
      assert(refused.getMessage.contains("No suitable driver"), refused.getMessage)
      assertEquals(one(new JdbcSource(url)), "force_generic_plan")
    finally
      if ours && !org.postgresql.Driver.isRegistered() then org.postgresql.Driver.register()
      cl.close()