# WP17: `JdbcSource` over a `javax.sql.DataSource` (A-O10)

Draft 0.39, 2026-12-08. The plan: `ORM-1.1-PLAN.md`, WP17. The stack keeps Agroal (without JTA) or takes HikariCP; the
ORM needs a connection source over whatever data source it is given.

## What is built

`scala-ee-orm-jdbc`, `JdbcSource`, now three kinds:

| Kind | Connections | Pooling | Plan setting (E-O19) |
|---|---|---|---|
| `new JdbcSource(url, properties, maxIdle)` (1.0, unchanged) | `DriverManager` | idle list here | the `options` property, as before |
| `JdbcSource.over(dataSource, maxIdle = 8, genericPlans = true)` | `dataSource.getConnection`, a new one each time (`PGSimpleDataSource`) | idle list here | `set plan_cache_mode = force_generic_plan` when opened |
| `JdbcSource.pool(dataSource, genericPlans = true)` | borrowed from a pool for each lease, closed (given back) on release | the pool's | sent once per physical connection (keyed weakly by the unwrapped `PGConnection`) |

Decisions taken here (ordinary design, the owner's delegation):

* **Parameters are bound with `setObject(i, text, Types.OTHER)`** on every kind, which pgJDBC sends as untyped text,
  the same as `setString` under `stringtype=unspecified`. A data source therefore needs no pgJDBC property of the ORM's:
  `stringtype` and `prepareThreshold` (set per statement through `PGStatement` in pool mode) are no longer
  preconditions. The URL kind still sets its properties as in 1.0.
* **A broken connection** (the release's `broken`, or a statement, commit or rollback that failed with SQLSTATE 08xxx or
  57P0x) never goes back: the own idle list closes it, a pool's is `abort`ed. HikariCP evicts an aborted connection.
  Agroal 3.2 closes the physical connection on `abort` but does not drop it from the pool; it drops a connection whose
  failure its exception sorter calls fatal. **The stack configures Agroal with
  `exceptionSorter(new PostgreSQLExceptionSorter)`** (or `validateOnBorrow`), otherwise a connection the server ended
  stays in the pool. This is Agroal's documented behaviour, not something the ORM can repair from outside.
* `genericPlans = false` sends no setting, for a data source whose `options` carry it already.
* A data source must hand out pgJDBC's connections or wrappers that unwrap to `PGConnection` (`failure` reads
  `PSQLException`'s constraint name for `UniqueViolation`).
* `close()` of a pool kind closes nothing of the pool: the pool belongs to the application.

## Verification

`Wp17Suite` (4 cases, the laboratory; Agroal 3.2.1 as a test dependency of `pocTests`, from the Coursier cache, no
download):

| Case | Shows |
|---|---|
| plain `DataSource` | `PGSimpleDataSource` without any property: aggregate read, change, save, a query with an untyped parameter, a transaction; `plan_cache_mode` is `force_generic_plan`; one idle connection reused |
| Agroal | each lease borrows and gives back (`activeCount` 0 after leases and a transaction); one physical connection reused; the plan setting on it |
| broken | the backend terminated (`pg_terminate_backend`): inside a transaction and outside one, the connection is discarded and the pool hands out another; `genericPlans = false` leaves `plan_cache_mode` at `auto` |
| URL kind of 1.0 | unchanged: the plan setting from `options`, idle connections reused, the round trip |

Full regression, `apiCheck` and `conformanceCheck`: see the commit's run (section below).

Run of the commit: `pocTests/testFull` 32 suites green (167 passed lines with the pilots), `pilotUser` and `pilotGallery` green, `apiCheck` PASS (fixture MiMa 3, TASTy-MiMa 3; the tool's TASTy classpath now has java.sql and what it refers to; one exclusion for the private `failure` default getter, `api-check/exclusions.txt`), `conformanceCheck` PASS.

## A driver from another class loader (the stack's finding, 2026-12-08)

Two modules' lab suites in one sbt JVM: the second failed with "No suitable driver". pgJDBC had registered with
`DriverManager` from the first module's class loader, and `DriverManager` offers a driver only to classes that see its
class.

* `JdbcSource.byDriver(driver, url, properties, maxIdle)`: the URL kind over `driver.connect`, no `DriverManager`; the same
  properties (`stringtype`, `prepareThreshold`, the plan setting in `options`).
* `new JdbcSource(url, …)` asks `DriverManager.getDriver(url)` first; where it offers none, `ServiceLoader[Driver]` over the
  ORM's class loader and then the thread's context class loader finds one that accepts the URL (kept per URL), and
  `connect` is called on it. Without either, `DriverManager`'s own "No suitable driver" stands.
* `JdbcSource.over(dataSource)` never needed `DriverManager`: `JdbcSource.over(new PGSimpleDataSource { setURL(url) })`
  works in any class-loader arrangement.
* `DriverLoaderSuite` (the laboratory): pgJDBC loaded a second time in a `URLClassLoader` of its own; `byDriver` over that
  driver; then this loader's driver deregistered, so that `DriverManager.getConnection` fails as in the stack, and
  `new JdbcSource(url)` still connects with the plan setting (the driver re-registered after).