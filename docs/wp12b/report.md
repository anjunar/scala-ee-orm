# WP12b: deferred values, large columns read on access

Draft 0.47, 2026-12-08. The package is in `ORM-1.1-PLAN.md` (WP12b; F-C4-1, found by the coordinator: the stack's
`Core#Media.data` and `preview_data` are `oid` columns of JPA `@Lob Array[Byte]`, and every load of a medium would read
their bytes). The owner was away ("Kläre so viel wie möglich selbst"); the decisions below are mine.

## The decision: a value type, not a lazy column, and not a proof

The coordinator asked for one of two: build a lazy column, or prove that the stack's reads never select it. A proof
does not hold: a medium is loaded whole by every `Ref.get` (an account's image, a gallery picture's thumbnail) and by
every list of media, and an aggregate load selects every column. A lazy scalar holder would need an unload for scalar
properties in Property, which has it for collections only (7.9), and a change in another repository. So it is the
`Deferred[T]` value type that architecture 3.4 names: explicit like `Ref`, built in this repository alone, and the
loads of every other member stay as they are (G3).

## The type

```scala
final class Media extends Root:
  val data        = Property(Deferred.of(Array.emptyByteArray))
  val previewData = Property(Option.empty[Deferred[Array[Byte]]])

media.data.get.get                         // read on first access, one statement, then kept
media.data.set(Deferred.of(bytes))         // a new value, written by the next save
```

* `Property[Deferred[T]]` and `Property[Option[Deferred[T]]]`, `T` any type with a column (`Array[Byte]`, `String`, …).
  The column is `T`'s (`bytea`, `text`); the schema, the DDL manager and the live check see nothing else.
* No load selects it: a row answers the entity's id in its place (NULL where an optional column is NULL, which both
  databases test without reading the value). This holds for root loads, queries (they share the root's row), owned
  collections and owned to-one entities.
* `get` on a stored value reads the column through the session that loaded the row, one statement, and keeps it in the
  value; `NotLoaded` after that session closed or where the row is gone; `LoadInBatch` inside `Property.batch` (Q-O13).
* Compared by identity. A stored value, read or not, is never a change. `Deferred.of(x)` is a change even where `x` is
  what is stored: setting is the application's statement that it wants it written.
* The change record shows a stored value that was not read as `null` (`PropertyChange.before`); reading megabytes to
  record them would defeat the type.
* A stored value given to a new row (a copy) is read when the save needs it and written.
* Refused (`MappingException`): `@Localized` or `@Generated` on a deferred member, a deferred value in an array column,
  `Deferred[Option[T]]` (write `Option[Deferred[T]]`).
* One statement per value, not chunks of `@BatchSize`: a medium's bytes are read one at a time (served per request),
  and a chunk of several media's bytes would be the cost this type exists to avoid.

## What an update sends, measured (E-O44)

A save of an existing row sends every column's value in its JSON parameter and applies the changed ones (the masks of
5.3). With a deferred column that would mean reading the value to send it unused. The first build (9bead79) sent only
the changed columns. The coordinator asked whether that costs plan reuse: it does not, the statement texts are fixed per
aggregate (`PostgresStatements.update`, `SqliteStatements.updateSteps` are values built once; only the parameter's
content differs), so G3's scenarios have the same statements as before. But it was measured anyway, and it was slower:

| G3 save, p50 ORM / Hibernate 7.4 | pair 1 | pair 2 | pair 3 | mean |
|---|---|---|---|---|
| changed columns only | 1.46 | 1.40 | 1.41 | 1.42 |
| every column | 1.35 | 1.38 | 1.37 | 1.37 |

Three alternating pairs, `g3Bench 21 50 reuse`, the forked JVM and the laboratory's postmaster pinned to the P-cores
under `LOADRUN.lock` (`evidence/E-O44-update-shape-ab.txt`). The absolute medians and the p99 agree in every pair.
**Decision:** an update sends every column again, as before WP12b, except a deferred column it does not write (one
filter, only for classes that have one). Sent unchanged, a deferred column would be read for nothing.
## Gates

* `pocTests`, `Wp12bSuite` on PostgreSQL and SQLite: the schema (column types, nullability), the statement texts of
  the root load, the root row of queries and the owned collection's load without the deferred columns, the refusals;
  insert (one statement on PostgreSQL); a load and a list without the bytes; a first access in one statement, a second
  in none; an optional NULL in none; read values no change; a rename that leaves the bytes stored; a set value written,
  its record; a copy to a new row; `NotLoaded` after the session; `LoadInBatch`; the DDL manager's create and an empty
  drift on both databases. 207 tests in all.
* G2: three `deferred:` lines on all seven runtimes (`conformance/golden.txt`, `golden-sqlite.txt`).
* The user pilot: `Media.data` and `previewData` are deferred; the pilot reads a medium and asserts its bytes were not
  read until accessed.
* `apiCheck` PASS: `RefBinder.deferred` has a default (it would otherwise be a new abstract member of a 1.0 trait).

## For WP18

The move turns `Core#Media.data` and `preview_data` from `oid` into `bytea` (`ORM-1.1-PLAN.md`, WP18): `lo_get` into
the new column, length and checksum per row compared, then `lo_unlink`, in the same revision and transaction, a risky
step approved in the laboratory only; real data needs the owner's yes. The mapping is the pilot's.