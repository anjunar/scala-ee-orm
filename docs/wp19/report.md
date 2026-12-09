# WP19: what the architecture names and the code lacked (A-O11, F-UP3, F-UP8, D-S1)

Done 2026-12-09, draft 0.57. The plan's items (`ORM-1.1-PLAN.md`, WP19) and where each landed:

| Item | Built |
|---|---|
| `@Required` (3.2, 3.6) | On a `Ref` or an `Option` member, of a root or an owned entity: the column is `NOT NULL`, and `save` refuses an aggregate with an empty one before any SQL, all of them at once, as `ValidationFailed` (paths from the root: `owner`, `slots[0].tag`). A collection that is not loaded is not read. On a member of a type that always holds a value it is a model error |
| `ValidationFailed` (4.6) | `ValidationFailed(entity, id, violations: Vector[Violation(path, message)])`, an `OrmException`; a `Validator` may throw it too (Scala EE Validation keeps its own `ConstraintViolationException`) |
| `@OrderBy` (3.4) | On an owned set (element members) or a set of references (target members, joined in the load step): `"member [asc|desc], …"`, an embedded member by its dotted name, `id` too; ties by id. Refused on a list (its positions are its order), on a to-one entity, on an unknown, localized or array member |
| the owner key's name (F-UP8) | `@Column("email_id")` on an owned collection names its owner column; the user pilot's credentials use the application's `email_id` now |
| `@References` (D-S1, F-UP3) | `@References(classOf[Credential], OnDelete.Cascade)` on a `UUID` or `Option[UUID]` member: a foreign key to the entity's table (led by the tenant on a tenant's table, with its index), `Restrict` (default) or `Cascade`; never loaded through. The user pilot's `FlowToken.credential` has the application's key again (`Restrict`, as Hibernate's); its retention treats it as the application did |
| the development mode (4.1 rule 2, R-O6) | `db.developmentMode(report)`: when a session closes, each loaded root that differs from its snapshot is reported with its changed properties and the session's statement count; off by default, `null` turns it off |
| `@Unique`, `@Json`, `Lock.Update` | Done before: `@Unique` in WP13; the JSON column is `@JsonColumn` (WP12, it would shadow the JSON type); `Lock.Update` is `Query.forUpdate` and `get`/`find` with a `LockWait` (WP15) |
| `Fetch` | Not built: fetch plans are withdrawn (Q-O2); collections and references load on access in `@BatchSize` chunks (4.2) |
| a README | `README.md` |

`@References` takes a class literal: Reflection keeps no type arguments of an annotation, so D-S1's
`@References[Credential]` is written `@References(classOf[Credential])`; the instance is built on the JVM and on
Scala.js alike.

A save that violates a key of `@References` (`Restrict`) fails as `DatabaseError` with code 23503 (SQLite's foreign key
code): the code does not tell a removed row that is still named from a missing row named. `StillReferenced` stays the
answer of `delete` (4.4).

Tests: `Wp19Suite` (PostgreSQL and SQLite: `@Required` before any SQL, the load orders, the owner key's name, the keys
of `@References` with restrict and cascade, the development report; the refusals). The user pilot's schema test
expects the new key's index `Security#FlowToken_credential_id_idx (tenant, credential_id)`; `user.patch` regenerated
for `EMail.scala`, `RegistrationRetention.scala` and `security/FlowToken.scala`.