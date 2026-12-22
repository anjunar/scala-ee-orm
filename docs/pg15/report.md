# PostgreSQL 15 to 19 (1.2)

Draft 0.74, 2026-12-22. The owner's go of that day for the first package of the roadmap's first phase: the ORM ran on
PostgreSQL 19 alone, which was five weeks old, so whoever tried it on another server failed at the first save, with
`42883: function error_on_null(json) does not exist`. The package is done when the ORM's tests and the blog pass on 15 to 19.

PostgreSQL 15 is the oldest version its community supports: until 11 November 2027; 14 ended on 12 November 2026
([versioning policy](https://www.postgresql.org/support/versioning/)).

## What needed 19, or 17

| Where | Needed | Now |
|---|---|---|
| The assertion of a save (5.4) | `error_on_null`, 19 | `case when <every count matches> then <the answer> else jsonb_set_lax('{}', array[(select count(*) from guard)::text], null, true, 'raise_exception')::text end`; `jsonb_set_lax` is in 13 and later |
| A transaction's `timeout` (`docs/uow/design.md` 2.3) | `transaction_timeout`, 17 | from 17 on unchanged; on 15 and 16 `statement_timeout` and `idle_in_transaction_session_timeout` for the transaction |

Nothing else: the other statements, the DDL manager and the catalogue's queries passed unchanged.

**The assertion.** Both functions raise SQLSTATE 22004, so nothing changes for `AggregateDamaged`, `StaleAggregate` and
`saveAll`; only the text of the cause is another ("JSON value must not be null"). One text serves every version: the
statement does not depend on the server. The function's path argument counts a CTE's rows because PostgreSQL evaluates a
call whose arguments are all constants while it plans the statement, inside a `case` as well, and every save would fail.

**The time-out.** On 15 and 16 the server ends a statement, or a pause between two, that takes longer than the whole
transaction may. The ORM's own deadline (before each statement and before `COMMIT`) is the same on every version. So the
worst case differs: from 17 on the transaction ends at its limit, before that a statement that begins just before the
limit may run as long again. A stricter `statement_timeout` of the application stays. A statement the server ends is a
`DatabaseError` as before, with 25P04 from 17 on and 57014 on 15 and 16.

## The server's version

A source checks the server when it opens a connection (pgJDBC knows the version without a statement) or, on Node.js,
once per pool with `show server_version_num`. An older server is refused there, at the start of an application and not
at its first save: `SqlFailure` 0A000, "Scala EE ORM needs PostgreSQL 15 or later; this server is PostgreSQL 14".
`spi.PostgresVersion.Minimum` is the number.

New in the SPI, all concrete, so implementors of 1.1 keep working: `DbConnection.serverVersion`,
`Dialect.begin(options, server)`, `PostgresVersion`. `apiCheck` against 1.1.0: PASS.

## What was run

On Linux (x64), JDK 25, Node.js 26.15.1, the servers from Maven Central (`io.zonky.test.postgres`), each new, with
`--locale=C`.

| | 15.20 | 16.16 | 17.12 | 18.7 | 19.0 |
|---|---|---|---|---|---|
| `pocTests`, all 61 suites | 302 of 302 | 302 of 302 | 302 of 302 | 302 of 302 | 302 of 302 |
| The pilots (`GalleryPilotSuite`, `UserPilotSuite`) | 9 of 9 | 9 of 9 | 9 of 9 | 9 of 9 | 9 of 9 |
| The conformance program: HotSpot, Node.js, native image | equal to `golden.txt` | equal | equal | equal | equal |
| Scala EE Blog on the JVM: schema, first administrator, login, save, publish, list, a refused save | passed | passed | passed | passed | passed |

On 14.25 the blog's start and the conformance program on Node.js end with the message above.

Not run: `Wp18Suite` (it needs a schema only the owner's machine has), the blog on Node.js, Windows.

`PostgresVersionsSuite` is new (4 tests): the version, the statements of a time-out, the limits as the server has them,
a statement the server ends. The conformance program on Node.js has a line for the last one. Two tests changed:
* `Ap0Suite` compared the text of the assertion's cause; it compares the SQLSTATE now.
* `Phase2Suite` took `yesterday's` for a text that is no date. PostgreSQL 15 reads it as yesterday, 16 and later refuse
  it; the test has `no date's` now. The cursor's rule is unchanged: what the database reads as a value is one.

**The cost.** The update of an order with four owned collections and two changed lines on 19.0, the old text and the new
one in turn on one connection, 20 rounds of 1,000 saves each, three runs: medians 418, 400 and 418 µs with
`jsonb_set_lax`, 415, 418 and 426 µs with `error_on_null`. No difference beyond the noise of the machine.

## Continuous integration

`ci.yml` has a second job, one run per version from 15 to 18: the suites, the pilots and the conformance program without
the native image. The first job stays on 19 with everything.
