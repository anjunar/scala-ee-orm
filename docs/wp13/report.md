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
| `@Length(n)` | a text member | `character varying(n)` |
| `@Precision(p, s = 0)` | a decimal member | `numeric(p,s)` |
| `@SchemaIds(id, version)` | the class or a class it extends | the stable ids (9) of `id` and `version`, which the ORM's base classes declare |

A class-level `members` entry is a member's name or a column of the table (`tenant`, an owner's key column,
`position`). Default names follow PostgreSQL's: `<table>_<columns>_key` and `<table>_<columns>_idx`. These checks
refuse a mapping, with the class and member in the message:
* an unknown member;
* `@Length` on anything but text, or `@Precision` on anything but a decimal;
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
2. **`@Length` and `@Precision` are new annotations; `@Column(name)` stays 1.0's.** JPA's form, `@Column(length = …)`,
   would need a second constructor on `@Column`. Reflection gives no instance of an annotation built by a secondary
   constructor with arguments, and changing the primary constructor would break 1.0's binary API (apiCheck).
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
| `@Column(length = 80)` | `@Length(80)` |
| `@Column(precision = 12, scale = 2)` | `@Precision(12, 2)` |
| the platform's `id`/`version` ids in the DDL manager's model | `@SchemaIds(id = …, version = …)` on the platform's base class |