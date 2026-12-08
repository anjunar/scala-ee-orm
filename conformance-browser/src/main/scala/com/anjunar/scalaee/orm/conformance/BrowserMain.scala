package com.anjunar.scalaee.orm.conformance

import scala.concurrent.ExecutionContext
import scala.scalajs.concurrent.JSExecutionContext
import scala.scalajs.js
import scala.util.{Failure, Success}

import com.anjunar.scalaee.orm.Database
import com.anjunar.scalaee.orm.ddl.{DdlManager, MigrationOptions}
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.browser.{BrowserSqlite, BrowserSqliteSource}

/** G2 through sqlite-wasm (14.5): the slice on SQLite compiled to WebAssembly, linked to plain JavaScript (an ES
  * module), then the DDL manager adopting its tables (`ddl:`). On Node.js a database in memory, the lines on standard
  * output; in a browser's module worker the file `orm_conf.db` in OPFS (`opfs-sahpool`, created anew), each line posted
  * to the page, then `"<done>"` or `"<failed> …"`. The page's `?memory` (passed to the worker) uses a database in memory instead (a browser without
  * OPFS's synchronous access handles, such as Playwright's WebKit on Windows).
  */
object BrowserMain:
  private given ExecutionContext = JSExecutionContext.queue

  def main(args: Array[String]): Unit =
    val node = js.typeOf(js.Dynamic.global.process) == "object"
    val post: String => Unit =
      if node then println else line => js.Dynamic.global.postMessage(line)
    def failed(e: Throwable): Unit =
      if node then { System.err.println(s"failed: $e"); js.Dynamic.global.process.exitCode = 1 }
      else post(s"<failed> $e")
    val opened: js.Promise[BrowserSqliteSource] =
      if node || js.Dynamic.global.location.search.toString.contains("memory") then BrowserSqlite.memory()
      else BrowserSqlite.open("orm_conf.db", fresh = true)
    opened.toFuture.onComplete {
      case Success(source) =>
        try
          Conformance.run(source, post, Sqlite.dialect)
          // the DDL manager (14.6) on the same database: its history, its lock, its check
          val ddl     = new DdlManager(new Database(source, dialect = Sqlite.dialect), Sqlite.ddl)
          val adopted = ddl.migrate(MigrationOptions(adoptExisting = true), Conformance.roots*)
          val again   = ddl.migrate(Conformance.roots*)
          post(s"ddl: ${adopted.status} at revision ${adopted.revision}, then ${again.status}; history ${ddl.history().map(_._1).mkString(",")}")
          if !node then post("<done>")
        catch case e: Throwable => failed(e)
        finally source.close()
      case Failure(e) => failed(e)
    }
