# Scala EE ORM

The ORM of the Scala EE family: aggregates of property-based Scala 3 classes (Scala EE Property, Reflection) on
PostgreSQL and SQLite. An ordinary operation is one atomic SQL statement and one round trip; the same direct-style
`Session` runs on the JVM, in a native image, on Node.js (WebAssembly with JSPI) and, over SQLite, in the browser.

The design is [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md); each work package has its report under `docs/`; what each
release brings is in [CHANGELOG.md](CHANGELOG.md).

## A model and a session

```scala
import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{ListProperty, Property}

@Table("orders")
final class Order extends Root:                       // a root: id, version, its own table
  @Required val customer = Property(Ref.empty[Customer]) // a reference to another aggregate, NOT NULL
  val status = Property(Status.Open)
  val lines  = ListProperty[OrderLine]()              // owned: saved, loaded and deleted with the order

final class OrderLine extends Entity:
  val product = Property("")
  val qty     = Property(1)

val db = new Database(new JdbcSource("jdbc:postgresql://localhost/shop"))
db.session:
  val s     = Session.current
  val order = s.get[Order](id)                        // the root; its lines load on first access
  order.lines.add(line)
  s.save(order)                                       // one statement, checked against the loaded version
  s.query[Order].where(o => o.status === Status.Open).orderBy(_.id.asc).limit(20).list
```

Closing a session writes nothing: a change is saved by `save`. `db.developmentMode(println)` reports the roots a
session changed and never saved.

## Modules

| Module | What |
|---|---|
| `scala-ee-orm-api` | `Entity`, `Root`, `Ref`, `Deferred`, the annotations, the query language's expressions, the errors (JVM, Scala.js) |
| `scala-ee-orm-core` | `Database`, `Session`, the mapping, statements and query compiler, the dialect seam (`spi.Dialect`) |
| `scala-ee-orm-jdbc` | `JdbcSource` for PostgreSQL over pgJDBC or any `javax.sql.DataSource` |
| `scala-ee-orm-node` | PostgreSQL on Node.js over node-postgres |
| `scala-ee-orm-sqlite`, `-sqlite-jdbc`, `-sqlite-node`, `-sqlite-browser` | SQLite: the dialect, on the JVM, on Node.js (`node:sqlite`), in a browser worker (OPFS) |
| `scala-ee-orm-schema`, `-ddl`, `-validator` | the schema model and catalog diff, the DDL manager (migrations, backfills, hooks), `ormValidate`/`ormVerify` |
| `sbt-scala-ee-orm` | the sbt plugin: model checks, migration preview |
| `scala-ee-orm-validation` | Scala EE Validation before every save; unique keys as violations |
| `scala-ee-orm-cdi`, `-servlet`, `-rs`, `-rs-json`, `-json-mapper`, `-policy` | integrations: CDI sessions and transactions, the request's unit of work, JAX-RS, JSON with versions, Property Policy |

## Building

sbt 2 from PowerShell, with a PostgreSQL 19 laboratory on 127.0.0.1:54329 (see `CLAUDE.md`):

```
sbt --server "pocTests/testFull; pilotGallery/testFull; pilotUser/testFull; apiCheck; conformanceCheck"
```

`apiCheck` holds the modules of 1.0 binary compatible; `conformanceCheck` runs the same scenarios on every runtime and
compares them with `conformance/golden.txt`.