# Phase 5: tenants, localized text, inheritance, the pilot

State 2026-12-08, architecture draft 0.14. Phase 5 of 15 ("Tenant, locale and translations; inheritance; pilot: one
bounded context of the existing application moved over") is built on the JVM and verified against PostgreSQL 19.0 in
the laboratory. Evidence: E-O30 (`evidence/E-O30-phase5-tests.txt`): `pocTests/testFull` 65 tests (the 59 of phases 1 to
4 unchanged, 6 new), `pilotGallery/testFull` 3 tests, `conformanceCheck` on the JVM and on WebAssembly equal to
`conformance/golden.txt`.

## 1. Tenants (8.1)

`@TenantScoped` on a root class, or on a class it extends (a mapped superclass such as the application's
`AbstractEntity`), makes the aggregate a tenant's. The session carries the tenant: `db.sessionIn(SessionScope(tenant =
Some("a")))`.

* **Columns and keys.** Every table of the aggregate, the owned ones too, gets `tenant text not null` and a unique key
  `(tenant, id)`. The ownership foreign key is `(tenant, <owner>_id) → (tenant, id)` with `on delete cascade`; a
  reference from a tenant table to a tenant table is `(tenant, <member>_id) → (tenant, id)`. A reference across tenants
  therefore cannot be stored, by the ORM or by hand-written SQL (test: a save that names another tenant's writer fails
  with 23503).
* **Statements.** The statement texts stay fixed per root type: the tenant is a token in the text that the session binds
  as one more parameter (`Statements.Tenant`, `Session.prepared`). It is written on every insert, root and elements;
  `loadRoots`, each collection load, the update guard, `delete` and the lock carry `tenant = $n`. The owned rows of an
  update are reached through the guard, so they are the tenant's too.
* **Queries.** The compiler adds the tenant's condition to the root, to every explicit source, to every to-one join
  (references and owned entities) and to every `exists` source. A bulk `update` and `deleteWhere` select their rows
  through the same conditions.
* **No tenant, no statement.** A statement of a tenant-scoped aggregate in a session without a tenant fails with
  `IllegalStateException` before any SQL. A root loaded under one tenant and saved under another is `StaleAggregate`:
  the guard finds no row of the second tenant.

## 2. Localized text (8.2)

`@Localized` on a `String` or `Option[String]` member makes its column `jsonb`, one key per locale. The database names
its locales in order, `Database(locales = Seq("de", "en"))`; the session its own, `SessionScope(locale = Some("en"))`,
by default the first.

* **Read:** `coalesce(col ->> $locale, col ->> 'de', col ->> 'en')`, in loads, in rows of queries, in conditions and
  order keys. A member without a value in the session's locale reads the first locale that has one.
* **Write:** an insert writes `jsonb_build_object($locale, x)`; an update merges `coalesce(col, '{}') ||
  jsonb_build_object($locale, x)`, and `None` removes the session's key (`- $locale`), so the other locales stay. A bulk
  `update` of a localized column merges the same way.
* The row count, the single statement and the diff are unchanged: the diff compares the value as read, in the session's
  locale.

## 3. Single-table inheritance (3.5)

`@Discriminator(column = "kind")` on an abstract class makes it the base of a hierarchy whose concrete subclasses (its
variants) share its table; `@Discriminator("sq")` on a variant gives its value, by default the class's simple name. An
abstract class without the annotation stays a mapped superclass, as before.

* **The base's mapping** holds the columns of all variants together (its own first); a column only some variants have
  is nullable in the table. The discriminator column is `text not null` with a check over the variants' values. Two
  variants that map one column with different types, two equal values, and a member mapped onto the discriminator
  column are mapping errors.
* **Rows** carry the discriminator after the columns; hydration builds the class the row names and fills its own
  columns by position (`EntityMapping.rowPositions`). The identity map is per table, so a row is one instance whichever
  type asked for it.
* **Roots and elements.** A hierarchy can be a root (`Shape`: `Circle`, `Square`) or owned (`Field` in a form's list).
  Statements are the base's; `save` and `saveAll` take roots of one hierarchy together. `find[Square]` of a circle is
  `None`; a query of a variant adds its discriminator; a `Ref` may point at a base or at a variant.
* **Limits of 1.0.** Owned collections are declared on the base, not on a variant, and `@Generated` members too; an
  owned collection of a variant type is refused (own the base). Each is a `MappingException` naming 3.5.
* The variants are found in Reflection's registry (a closed world), not from a `sealed` hierarchy as 3.5 proposed; the
  registry is complete at run time and in the build's `ormValidate`, so the result is the same.

## 4. The pilot (14.2, decision 1)

`pilot/gallery` is a copy of the application's `features/gallery` domain model, ported, with `pilot/gallery/gallery.patch`
(`diff -u` of each original file against its port) and `pilot/README.md`. The application's repository is untouched.

* The picture (`Gallery#Image`) is tenant-scoped through the mapped superclass `AbstractEntity`; `title` and `alt` are
  localized with the application's `de` and `en`; its fields (`Gallery#Field`) are an owned list of a single-table
  hierarchy with the application's discriminator column `field_type` and values `text`, `boolean`, `number`.
* Table names, column names (`field_key`, `image_id`, `boolean_value`, `number_value`, `gallery_image_id`, `position`)
  and the `@SchemaId`s are the application's; the schema module reads the derived schema back without a difference.
* The application's JPQL and criteria queries (`countPublished`, `forMedia` through the thumbnail, `referencesMedia`,
  `publishedPages`, `list`, `GallerySearch`) are queries of 7 and pass in two tenants.
* What the port changed beyond the mapping, and what waits (the REST endpoints for XR-O4, the process engine), is in
  `pilot/README.md`.

## 5. Findings

| Id | Finding | Done |
|---|---|---|
| P5-F1 | An overload `session(scope)(body)` beside `session(body)` breaks the context function of every existing `db.session: …` (the compiler cannot choose before typing the block) | Named `sessionIn(scope)(body)` |
| P5-F2 | A deleted element of an owned hierarchy is no longer in memory, so its change could only name the base | `ElementSnapshot` keeps the element's class; the change names the variant |
| P5-F3 | `Session.rows(sql"…")` gets no tenant condition: 8.1 asks a typed SQL escape to declare its sources, which `Fragment` cannot yet | Open; documented in 8.1 as a rule for the caller. Not needed for 1.0 |
| P5-F4 | 8.2's expression index per locale and the administrative `MapProperty[Locale, String]` view are not built | Open, after 1.0; the pilot's queries do not need them |
| P5-F5 | The application declares the field's label on each subclass, a limit of its I18n runtime; the ORM shares one localized member of the base | The pilot keeps one label; two of the three stable ids of the label columns are gone (pilot/README.md) |
| P5-F6 | Property's release notes move the family to Reflection 1.0.1 at publication (owner's decision of 2026-12-08); the ORM builds against 1.0.0 | The ORM moves with the family at release (`reflectionV`), nothing to do before |

## 6. What did not change

The 59 tests of phases 1 to 4 pass unchanged, including the statement counts of 4.2 and the plan of 5.2; aggregates
without tenant, localized member or hierarchy send no token and no extra parameter; their texts are the same but for
an alias `r` in `delete` and the lock. The conformance
program gives the golden output on HotSpot and on WebAssembly.
