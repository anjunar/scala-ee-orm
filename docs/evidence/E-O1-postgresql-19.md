# E-O1: PostgreSQL 19, what it has and what it has not

Read on 3 December 2026. Notes in my own words; the pages are the authority.

Sources:

* Release notes: <https://www.postgresql.org/docs/19/release-19.html> (release date given there: 2026-11-19)
* `INSERT`: <https://www.postgresql.org/docs/19/sql-insert.html>
* `WAIT`: <https://www.postgresql.org/docs/19/sql-wait.html>
* Comparison functions: <https://www.postgresql.org/docs/19/functions-comparison.html>

## In the release, and used by the design

| Feature | What the pages say | Use in the design |
|---|---|---|
| `error_on_null(anyelement)` | Returns its argument, or raises an error if the argument is NULL. Documented among the comparison functions. The SQLSTATE is not stated there | An assertion inside a statement (architecture 5.4) |
| `INSERT … ON CONFLICT … DO SELECT [FOR UPDATE / NO KEY UPDATE / SHARE / KEY SHARE] [WHERE …]` | Returns the conflicting row instead of updating it; a `RETURNING` clause is required; needs `SELECT` privilege, and `UPDATE` privilege with a locking clause. Only non-deferrable constraints and unique indexes can be arbiters; exclusion constraints cannot | Get-or-create for aggregates with a natural key (11) |
| `WAIT FOR LSN 'lsn' [WITH (MODE …, TIMEOUT …, NO_THROW)]` | Waits until a standby has replayed, written or flushed the given position, or a primary has flushed it. Returns `success`, `timeout` or `not in recovery`. Must be a top-level command; not allowed while the transaction holds a snapshot, nor, on a standby, while the session holds a lock. Compares numeric positions only, not timelines | Read-your-writes on standbys, after 1.0 (11) |
| `pg_plan_advice`, `pg_stash_advice` | Modules to stabilise planner decisions, the second per query id | Pinning plans of the mapper's fixed statement texts (5.6, 11) |
| Quicker foreign-key checks; `lz4` as default TOAST compression; aggregation before joins; better semijoin planning | Performance items | Nothing to do |
| `NOTIFY` wakes only backends that listen to the channel | Performance item | Invalidation and change feeds, later |
| `COPY TO … (FORMAT json)`; `json_array()` over no rows returns `[]` | | Exports, later |
| Casts between `bytea` and `uuid` | | — |
| `REPACK`, also `CONCURRENTLY` | Replaces `VACUUM FULL` and `CLUSTER` | Operations after large migrations |

## Not in the release notes

Searched for and not found: SQL/PGQ (`PROPERTY GRAPH`, `GRAPH_TABLE`), `FOR PORTION OF`, `GROUP BY ALL`. The notes
mention temporal tables only as a new documentation section.

## From earlier releases, relied on

* 18: `uuidv7()`, `RETURNING` with `old` and `new`, virtual generated columns, temporal constraints.
* 17: `MERGE … RETURNING`, `JSON_TABLE`.

## Not verified

No statement that needs PostgreSQL 19 was run: the experiments used 18.6.
