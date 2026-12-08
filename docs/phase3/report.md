# Phase 3 on the JVM: report

**8 December 2026 · architecture draft 0.11 · PostgreSQL 19.0, pgJDBC 42.7.13, JDK 25, Scala 3.9.0, sbt 2.1.2**

Phase 3 of the roadmap (`ARCHITECTURE.md` 15) is the schema module (9), the build-time checks `ormValidate` and
`ormVerify` (10.4) and the sbt plugin that runs them. This report says what was built, what the tests show and what is
left.

## 1. What was built

| Item | Where | Form |
|---|---|---|
| The derived schema | `core/SchemaModel.scala` | `Schema.derive(mapping, roots)`: a `SchemaDef` of `TableDef`s with columns (PostgreSQL's canonical type names, so that a comparison with `format_type` is one of strings), constraints and indexes. `db.schema(roots*)`; `SchemaDef.create` is the DDL of an empty database, foreign keys as `alter table` after every table |
| Names | `Schema.name` | `t_pkey`, `t_col_fkey`, `t_cols_key`, `t_col_check`, `t_col_idx`, cut to PostgreSQL's 63 bytes with a hash. A violation names the member it comes from (`ConstraintDef.source`, 4.6) |
| Constraints | `Schema.table` | the primary key; ownership as a cascading foreign key with a deferrable unique key on (owner, position) for a list and on the owner for a to-one entity (5.6); a foreign key per `Ref` (also inside `Option`); a check per enum column with its cases |
| Indexes | `Schema.table` | every foreign key column no unique key leads with, and every member with `@Index` |
| Stable ids | `api/Annotations.scala`, `Schema.comments` | `@SchemaId("…")` on a class or a member, stored as a comment `scala-ee-orm id=…` on the table or column |
| The catalogue | `schema/Catalog.scala` | the current schema's tables with columns, constraints, plain indexes and ids, read in one statement from `pg_catalog` as JSON |
| The comparison | `schema/SchemaDiff.scala` | `Change(kind, subject, sql, safe, phase)`: tables and columns matched by id, then by name; a constraint or index of the same definition under another name is renamed. Safe: additive changes, renames, `drop not null`, defaults, ids. Unsafe: type changes, `set not null`, drops. Tables the mapping does not know are left alone |
| The three modes | `schema/SchemaManager.scala` | `validate` (throws `SchemaMismatch`), `applySafe` (the safe changes in one transaction, then `SchemaMismatch` if unsafe ones remain), `plan` (the statements of every change); `run(db, mode, roots*)` at start-up |
| `ormValidate` | `validator/OrmValidator.scala` | no database: the mapping of every concrete `Root` Reflection's registry describes (or the given ones), the derived schema, every statement rendered. Codes below |
| `ormVerify` | the same | `ormValidate`, then every statement of every root (load, insert, save, delete, lock, each load step) `PREPARE`d and deallocated against a real database through a plain JDBC statement, then the schema compared |
| The sbt plugin | `sbt-scala-ee-orm/` | `com.anjunar:sbt-scala-ee-orm`, built like Scala EE CDI's: `ormValidate` and `ormVerify` run the validator's `Main` in a forked JVM over the module's run-time class path and the validator, resolved in a configuration of its own (`OrmTool`); `ormRoots`, `ormVerifyUrl` (`SCALA_EE_ORM_URL`), `ormValidateOn` (`test`, `package`) |

Codes: **ORM001** a mapping error (also an entity that cannot be constructed, a type without a column mapping);
**ORM002** a `Ref` to a class that is no `Root` is a compile error (`Ref[T <: Root]`), so it never reaches the
validator; **ORM003** a `@BatchSize` below 1; **ORM004** a persistent member that is not a stable `val`, also a `var`
holding a property, which the mapping would otherwise leave out without a word; **ORM005** the schema cannot be
derived (two classes on one table, a duplicate `@SchemaId`, a reference outside the roots); **ORM006** a statement
cannot be rendered; **ORM101** a statement the database refuses; **ORM102** the schema differs.

## 2. Tests

`Phase3Suite`, six tests against the laboratory (`sbt --server "pocTests/testFull"`; 48 tests in all, green, judged by
the log and not by sbt's exit code):

1. The derived schema, created, reads back from the catalogue without a difference; `validate` and `applySafe` find
   nothing.
2. Constraints: the enum check and the ownership key refuse by name (`orders_status_check`,
   `order_line_order_id_fkey`), positions swap inside one statement (deferrable), a delete cascades.
3. Drift: a dropped index, a dropped column, an extra column, a column made `not null`. `applySafe` applies the three
   safe ones in one transaction and refuses the drop, which `plan` prints; `validate` passes once it is gone.
4. Renames by stable id: `MemoV1` → `MemoV2` renames a column (data kept), adds one with its index; `MemoV2` →
   `MemoV3` renames the table, its key constraint and its index; the old class then no longer fits.
5. `ormValidate`: the Order slice passes; `BadModel.scala`'s classes give ORM003, ORM004 and ORM001; two versions of
   one table give ORM005.
6. `ormVerify`: the slice passes against the database; after a column rename every affected statement fails with
   ORM101, the load step `Order.lines` among them.

The plugin, in this build's metabuild on `pocTests` (E-O25): `ormValidate` and `ormVerify` pass for the slice in about
0.5 s of forked JVM each; with `MemoV1` among the roots `ormVerify` found that the test database no longer has its
table (test 4 renamed it), a real finding; with every root of the registry `ormValidate` fails with the four findings
of `BadModel.scala` and the shared `memo` table.

## 3. Findings and decisions on the way

* **P3-F1** A `var` holding a property is no logical property for Property's resolver, so the mapping silently left
  it out. The validator now finds it through Reflection (`PropertyKind.Var`) as ORM004.
* **P3-F2** Two classes on one table were not reported when one of them was reached twice; the check is by class now.
* **P3-F3** `PREPARE` through the ORM's `JdbcSource` would rewrite `$n` to `?`; `ormVerify` uses a plain statement, so
  PostgreSQL types the parameters from their casts as at run time.
* **P3-F4** The XR-O2 switch (E-O24) landed during this phase: collections load on any access (4.2).

## 4. What is left

* Source positions in the findings (10.4 asks for them): the validator names the class and member; positions need
  Reflection's source data, as CDI's RR-12. After 1.0 unless the owner wants it earlier.
* The sbt plugin's scripted test against the published plugin, and `publishLocal` of the plugin with the family's
  joint release (no local 1.0.0, 14.2 decision 10).
* Tenant keys (8.1) in the derived schema come with phase 5; inheritance's discriminator checks too.
