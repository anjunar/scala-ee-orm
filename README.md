# Scala EE ORM

An ORM for Scala 3 that stores aggregates of property-based classes (Scala EE Property, Reflection) in PostgreSQL and
SQLite. An ordinary operation is one atomic SQL statement and one round trip. The same direct-style `Session` runs on
the JVM, in a GraalVM native image, on Node.js (WebAssembly with JSPI) and, over SQLite, in the browser.

* **The aggregate is the unit.** A root and everything it contains are saved, versioned and deleted together.
* **Nothing is written unless you save.** Closing a session writes nothing; `save` sends the difference to what was
  loaded, guarded by the root's version.
* **Collections and references load when they are first used**, in chunks.
* **Queries are typed Scala**, captured from lambdas over the model.
* **Queries can stay live** (from 1.2 on): `db.live` runs a piece of code again when a commit changed what it read.

The ORM is a member of the [Scala EE family](https://docs.anjunar.com/en/start/family), Jakarta EE's concepts in
Scala 3, where it stands in for Jakarta Persistence and Hibernate ORM. A transaction of the ORM ends at its database;
[Scala EE Transaction](https://github.com/anjunar/scala-ee-transaction) takes mail and a second database into it.

**Documentation: [docs.anjunar.com/en/guides/orm](https://docs.anjunar.com/en/guides/orm)**

The family's entry on GitHub, with a link to every library: [anjunar/scala-ee](https://github.com/anjunar/scala-ee)

## Adding it to a build

```scala
// project/plugins.sbt
addSbtPlugin("com.anjunar" % "sbt-scala-ee-reflection" % "2.0.0")
addSbtPlugin("com.anjunar" % "sbt-scala-ee-orm"        % "2.1.0")

// build.sbt
lazy val app = project
  .enablePlugins(ScalaEeReflectionPlugin, ScalaEeOrmPlugin)
  .settings(
    reflectionScope := ReflectionScope.Annotated, // Root and Entity carry @reflect, so every entity is described
    libraryDependencies ++= Seq(
      "com.anjunar" %% "scala-ee-orm-core"        % "2.1.0", // Database, Session, the mapping, the query language
      "com.anjunar" %% "scala-ee-orm-sqlite-jdbc" % "2.1.0", // SQLite on the JVM; PostgreSQL is scala-ee-orm-jdbc
      "com.anjunar" %% "scala-ee-orm-ddl"         % "2.1.0"  // the DDL manager: migrations with a history
    )
  )
```

On PostgreSQL the ORM needs version 15 or later from 1.2 on; 1.1.0 needs PostgreSQL 19.

The ORM's plug-in adds `ormValidate`, which checks the mapping at build time without a database, and `ormVerify` and
`ormMigrationPreview`, which compare it with one. From 1.2 on `ormValidate` runs before the module's tests, `run` and
`package`; with 1.1.0 a build asks for it with `ormValidateOn := Set("test", "package")`. The plug-in needs sbt 2.1 and
Scala 3.9.0 or later; the family is built and checked on JDK 25.

1.1.0 is the current release, on Maven Central under `com.anjunar`. The branch `master` builds the next version's
snapshot, which is not published:
`sbt --server "publishLocal; sbtScalaEeOrm/publishLocal"` puts it into the local Ivy repository.

## A first example

```scala
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.ddl.{DdlManager, MigrationOptions}
import com.anjunar.scalaee.orm.sqlite.Sqlite
import com.anjunar.scalaee.orm.sqlite.jdbc.SqliteJdbcSource
import com.anjunar.scalaee.property.{ListProperty, Property}
import com.anjunar.scalaee.reflection.Reflection

@Table("orders")
final class Order extends Root:             // a root: id, version, its own table
  val customer = Property("")
  val lines    = ListProperty[OrderLine]()  // owned: saved, loaded and deleted with the order

final class OrderLine extends Entity:
  val product  = Property("")
  val quantity = Property(1)

// PostgreSQL: new Database(new JdbcSource("jdbc:postgresql://localhost/shop")) and new DdlManager(db)
val db = new Database(SqliteJdbcSource.file(java.nio.file.Path.of("shop.db")), dialect = Sqlite.dialect)
new DdlManager(db, Sqlite.ddl).migrate(MigrationOptions(), Reflection.of[Order]) // creates the tables, later migrates them

val id = db.session:
  val s     = Session.current
  val order = Order()
  order.customer.set("Ada")
  val line = OrderLine()
  line.product.set("Tea")
  order.lines.add(line)
  s.save(order)                             // one statement: the order and its line
  order.id.get

db.session:
  val s     = Session.current
  val order = s.get[Order](id)              // the root; its lines load on first access
  order.lines(0).quantity.set(3)
  s.save(order)                             // one statement, checked against the loaded version
  s.query[Order].where(o => o.customer === "Ada").list
```

Closing a session writes nothing: a change is saved by `save`. `db.developmentMode(println)` reports the roots a
session changed and never saved.

From 1.2 on a page, a cache or a log can follow the database:

```scala
val open = db.live:                         // runs now, and after each commit that changed what it read
  val orders = Session.current.query[Order].where(o => o.customer === "Ada").list
  println(s"Ada has ${orders.size} orders")

open.close()
```

With several servers on one PostgreSQL database, `ChangeRelay(db, source)` on each tells it what the others commit. With
the live models of [Scala EE WebSocket](https://github.com/anjunar/scala-ee-websocket) a page in the browser shows the
result, and only what differs is sent.

From 2.1 on a tenant's data can be divided once more, one space for each member of a site, say:

```scala
@TenantScoped @SpaceScoped
final class Page extends Root:
  @Unique val slug = Property("")           // unique within a space

db.sessionIn(SessionScope(tenant = Some("berlin"), space = Some(area))):
  Session.current.query[Page].list          // this area's pages, and no statement reads another's

db.sessionIn(SessionScope.everySpace("berlin")): // reads across them, writes nothing
  Session.current.query[Page].select(p => tuple(p.space, count)).groupBy(_.space).list
```

## Modules

| Artifact | Contents |
|---|---|
| `sbt-scala-ee-orm` | the sbt 2 plug-in: `ormValidate`, `ormVerify`, `ormMigrationPreview` |
| `scala-ee-orm-api` | `Root`, `Entity`, `Ref`, `Deferred`, the annotations, the query language's expressions, the errors (JVM, Scala.js) |
| `scala-ee-orm-core` | `Database`, `Session`, live queries, the mapping, statements and query compiler, the dialect seam (`spi.Dialect`) |
| `scala-ee-orm-jdbc`, `-node` | PostgreSQL on the JVM (pgJDBC or any `javax.sql.DataSource`) and on Node.js (node-postgres) |
| `scala-ee-orm-sqlite`, `-sqlite-jdbc`, `-sqlite-node`, `-sqlite-browser` | SQLite: the dialect, on the JVM, on Node.js (`node:sqlite`), in a browser worker (OPFS) |
| `scala-ee-orm-schema`, `-ddl` | the schema model and its comparison; the DDL manager (migrations, backfills, hooks) |
| `scala-ee-orm-validation` | Scala EE Validation before every save; unique keys as violations |
| `scala-ee-orm-cdi`, `-servlet`, `-rs`, `-rs-json` | CDI sessions and transactions; a unit of work per request, on a servlet or a REST application |
| `scala-ee-orm-json-mapper`, `-policy` | the JSON mapper over a session, with versions; the Property Policy's facts from the database |
| `scala-ee-orm-validator` | the program `ormValidate` runs in a forked JVM; resolved by the plug-in |

## Documentation

The family's documentation is one site, [docs.anjunar.com](https://docs.anjunar.com/en). It describes the 1.1 line and
[marks what comes with 1.2](https://github.com/anjunar/scala-ee-docs/blob/master/content/en/start/next.md).

* [ORM guide](https://docs.anjunar.com/en/guides/orm): the model, the database and the session, loading and saving,
  versions, queries, validation, transactions, texts in several languages, schema migrations.
* [Transaction guide](https://github.com/anjunar/scala-ee-docs/blob/master/content/en/guides/transaction/index.md):
  one transaction over the database, mail and a second database, with a log and recovery.
* [Tutorial, chapter 2](https://docs.anjunar.com/en/tutorial/database): the database of a complete application.
* Reference: [annotations](https://docs.anjunar.com/en/reference/annotations),
  [the plug-in's keys](https://docs.anjunar.com/en/reference/build),
  [diagnostic codes](https://docs.anjunar.com/en/reference/diagnostics),
  [modules](https://docs.anjunar.com/en/reference/modules).

In this repository:

| Document | For |
|---|---|
| [Architecture](docs/ARCHITECTURE.md) | the design and its decisions; each work package has its report under `docs/` |
| [Changelog](CHANGELOG.md), [release](docs/release-1.1.md) | what each release brings; the gates and the owner's steps to publish |

## Building from source

sbt 2.1 from PowerShell, Scala 3.9.0, JDK 25, Node.js for Scala.js, and a PostgreSQL 19 laboratory on
127.0.0.1:54329 (`CLAUDE.md` says how to start it). The other members come from Maven Central. Continuous integration
runs the suites on PostgreSQL 15, 16, 17 and 18 too; keep new SQL to what 15 has, or ask the server's version.

```text
sbt --server "pocTests/testFull; pilotGallery/testFull; pilotUser/testFull; reflectionCheck; apiCheck; conformanceCheck"
```

`reflectionCheck` reads the class files of the published JARs and fails where one uses reflection at run time;
`apiCheck` compares the API with the published version that `SCALA_EE_API_BASELINE` names; `conformanceCheck` runs the same scenarios on every runtime and
compares them with `conformance/golden.txt`. The laboratory's cluster lives in `target/pg19lab`, so never run
`sbt clean` here.

## Licence

MIT ([LICENSE](LICENSE)).
