# WP13: unique keys, composite indexes, sizes, stable ids of inherited columns (1.1, A-O4, A-O11, F-UP6, F-UP7)

Draft 0.50, 8 December 2026. Begun before WP15 and parked on the local branch `wp13-keys` when the coordinator moved
WP15's locks and WP14's callbacks ahead (21:40Z). It was finished after them, on top of them. The stack needs it before
the data move (A-O6): its unique keys and composite indexes must exist in the schema the ORM derives. Otherwise the DDL
manager reports the database's keys as drift, or plans to drop them.

## What is built

| Annotation | Where | Schema |
|---|---|---|
| `@Unique(name = "", members*)` | a member, or a class (composite, several allowed) | a unique key; on a tenant's table (8.1) led by `tenant`: unique within a tenant |
| `@UniqueAcrossTenants(name = "", members*)` | as `@Unique` | the columns alone, without the tenant; on a table without a tenant the same as `@Unique` |
| `@Index(name, members*)` | a member (`@Index()`, as in 1.0), or a class (composite, several allowed) | an index on the columns in the given order |
| `@Column(length = n)` | a text member | `character varying(n)` |
| `@Column(precision = p, scale = s)` | a decimal member | `numeric(p,s)` |
| `@SchemaIds(id, version)` | the class or a class it extends | the stable ids (9) of `id` and `version`, which the ORM's base classes declare |

A class-level `members` entry is a member's name or a column of the table (`tenant`, an owner's key column,
`position`). Default names follow PostgreSQL's: `<table>_<columns>_key` and `<table>_<columns>_idx`. These checks
refuse a mapping, with the class and member in the message:
* an unknown member;
* a length on anything but text, a precision or scale on anything but a decimal, or both on one member;
* a scale beyond the precision;
* a member-level annotation with `members`;
* two keys or indexes of one name.

Around the schema:
* **Extra indexes:** an index the database has and the mapping does not (an operator's tuning) can be no drift.
  * The DDL manager: `MigrationOptions(extraIndexes = true)`, `DdlManager.drift(extraIndexes = true)`, `Drift(…, extraIndexes)`.
  * The schema module: `SchemaDiff(expected, actual, keepExtraIndexes = true)`.
  * The default stays 1.0's: such an index is drift, and `SchemaDiff` drops it (`UNSAFE`).
* **Widening** (`Planner.widening`). These are planned changes of type that keep every stored value:
  * a sized text to a longer one or to `text`;
  * a decimal to one of the same scale and more precision, or to `numeric`.

  A narrowing is refused, as other type changes are: a manual migration.
* **SQLite** names the violated key. Its message names columns, not the constraint (`UNIQUE constraint failed: t.a, t.b`).
  `Dialect.uniqueColumns` reads the table and columns, and `Schema.uniqueKeyOn` finds the key's name in the mapping
  (`Mapping.known`). So `UniqueViolation.constraint` is the same on both databases.

WP8's `UniqueKeys` (Validation's violation for a refused key) still takes the pairs of name and path from the
application. Filling it from `@Unique` would need a `TypeToken` for a class known only at run time. It is left for
when the stack's screens use it.

## Decisions (mine, recorded)

1. **A separate `@UniqueAcrossTenants`** in place of a flag on `@Unique`. The stack's tenant tables have many keys
   without the tenant: a purchase's `purchase_id`, a token's hash, a credential's id. A key across tenants is a
   statement about data isolation, so it should be visible in the code. A boolean among the named arguments would hide it.
2. **`@Column` widened the JPA way, on Reflection 1.1** (the coordinator's decision of 22:16Z, by recommendation). The
   primary constructor is `Column(name = "", length = 0, precision = 0, scale = 0)`; 0 is no size and an empty name the
   derived one. 1.0's `@Column("x")` is kept as the secondary constructor `this(name)`, so its binary API stays:
   `apiCheck` against 1.0 is PASS (MiMa 0, TASTy-MiMa 0). Reflection 1.0 gave no instance of an annotation built by a
   secondary constructor with arguments; Reflection 1.1 (ec641bb) does, so master moved its pin from 1.0.1 to
   1.1.0-SNAPSHOT, as the siblings did. The branch's first form, separate `@Length` and `@Precision`, never reached
   master. The `1.0.x` branch stays on Reflection 1.0.1.
3. **PostgreSQL's default names, and a duplicate name is refused.** These are the names PostgreSQL gives a constraint
   it names itself, so a key created by hand compares equal. The schema module renames a key or index whose definition
   is identical, so the stack's `uq_…` names need no `name =`. The pilot keeps the derived names.
4. **Extra indexes are opt-in.** On by default, an index the mapping lost would go unnoticed. Off, the stack's operator
   indexes block a migration until they are mapped or the option is set; that is the safer failure.
5. **SQLite: sizes are documentation, keys are enforced.** SQLite stores text of any length and keeps a decimal's text.
   The DDL writes the declared types, so a database moved to PostgreSQL gets the same schema. The application keeps
   its own length checks (Validation's `@Size`), as with Hibernate.

## Tests

`Wp13Suite` (7):
* the schema: keys within the tenant, composite indexes, sizes, the inherited columns' stable ids;
* the refusals (an unknown member, a length on a number, a scale beyond the precision, a composite key on a member,
  two keys of one name);
* widening, and a refused narrowing;
* `SchemaDiff` keeping an extra index on request;
* a violated key named on PostgreSQL, within the tenant, and on SQLite from the mapping;
* the DDL manager: it creates the keys and indexes, finds no drift, and takes an operator's index as none on request.

G2: `keys: violated c_key_code_key; short abcdefgh; amount 1234.56` on all seven runtimes.

The user pilot (F-UP6, F-UP7 closed; `pilotUser/testFull` 6 of 6) declares:
* the application's six unique keys: the user's nickname key, the e-mail's value, the role's name, and three on
  credentials (WebAuthn id, Twitch user, Google subject; a `GoogleCredential` stand-in carries the third, since
  Google sign-in is not a file of the user feature);
* FlowToken's `(purpose, secret_hash)` and `(credential_id, purpose)` indexes;
* the application's lengths;
* `@SchemaIds` on `AbstractGlobalEntity`.

The pilot also checks that a violated role name is named, and that an operator's index on `Core#User` is drift unless kept.

## The stack's migration

| JPA / Hibernate | 1.1 |
|---|---|
| `@Table(uniqueConstraints = @UniqueConstraint(columnNames = {"tenant", "value"}))` on a tenant's table | `@Unique` on the member (the tenant comes first by itself) |
| the same without `tenant` on a tenant's table | `@UniqueAcrossTenants` |
| `@Column(unique = true)` | `@Unique` (within the tenant) or `@UniqueAcrossTenants` |
| `@Table(indexes = @Index(columnList = "purpose, secret_hash"))` | `@Index("", "purpose", "secretHash")` on the class |
| `@Column(length = 80)` | the same (`@Column(name, length = 80)` with a name) |
| `@Column(precision = 12, scale = 2)` | the same |
| the platform's `id`/`version` ids in the DDL manager's model | `@SchemaIds(id = …, version = …)` on the platform's base class |

## F-C4-2: an ORM annotation without an instance is a model error (ORM009)

The stack found it (2026-12-08): sbt-scala-ee-cdi 1.1.0-SNAPSHOT still generated descriptors with Reflection 1.0.1. There
`@Column("x")`, a secondary constructor since this package, has no instance; Reflection warns R102 only, and the mapping,
which read the instances, fell back to the derived column name without a word.

* `Mapping.requireInstances` refuses every annotation of the ORM's own (a class directly in `com.anjunar.scalaee.orm`)
  that Reflection describes without an instance: on the entity class and its ancestry, on every member the mapping reads
  (an `@Embedded` class's too). The `MappingException` names the member and the annotation and says "Reflection older
  than 1.1 cannot instantiate secondary annotation constructors; move the reflection version (build or sbt plugin) to 1.1".
* `ormValidate`/`ormVerify` report it as **ORM009** (`OrmValidator.codeOf`); the sbt plugin adds that the descriptors come
  from Reflection older than 1.1 and that `sbt-scala-ee-reflection`, or a plug-in that brings its own Reflection, must move.
* Annotations of other packages are left as they were: the ORM refuses only what it would otherwise misread.
* `NoInstanceSuite` simulates the missing instance with an `Annotation` of its own (this build runs Reflection 1.1, which
  gives `@Column("x")` one): the error, its code, no error with an instance or for another package, and the real
  descriptors mapping `@Column("display")`.

## F-C4-10 (2026-12-09, draft 0.66)

Found by the stack's video module: every foreign key had a derived index, also where a key of its table already led
with the same columns (`(tenant, video_id)` next to a unique `(tenant, video_id)`, or `(tenant, file_id)` next to a unique
`(tenant, file_id, position)`). Such an index serves no query the key does not, and costs every write. Now a foreign
key's index is derived only where no unique key, primary key or composite `@Index` of the table leads with its columns
in the same order, the tenant included; a key in another order (`(tenant, position, file_id)`) does not cover it.

What an application sees after the upgrade:

* **DDL manager.** The next `migrate` (and `ormMigrationPreview`) plans `drop index <table>_<column>_idx` for each index
  an earlier version derived and the model no longer has: a `Locking` change without an approval, in one revision with
  whatever else the model changed. No data is touched; the live check finds no drift before or after (the history
  holds the earlier model with the index).
* **Schema module.** `SchemaDiff` names the index as `safe drop index`: `apply-safe` drops it; `validate` reports it
  as a difference until then, as any change of the derived schema; `plan` prints it. An index the table's keys do not
  lead with (an operator's own) stays an unsafe drop, or none with `keepExtraIndexes`.
* An application that wants the index anyway declares it with a class `@Index`.

`FC410Suite` (PostgreSQL and SQLite): the three shapes of the stack (the exact key, a key that leads with it, a longer
key and a composite `@Index` naming the tenant), keys in another order keeping their own indexes, the schema module's
safe drop next to an operator's unsafe one, and the upgrade: a history whose revision 1 holds an earlier model with
the four derived indexes, migrated to revision 2 by four index drops alone, no approval, no drift, the keys still
refusing a duplicate.
