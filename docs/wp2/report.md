# WP2: i18n in the ORM core, after `hibernate-i18n`

Draft 0.43, 2026-12-08. The owner: "Wir brauchen auch noch i18n wie hibernate-i18n, aber diesmal direkt im ORM
drinnen, nicht als Plugin." The package's seven steps are in `ORM-1.1-PLAN.md` (WP2); decisions D-I1 to D-I5 there.
`@Localized` stays the JSON column per member (D-I1) under the aggregate's one version (D-I2).

## Step 1: the fallback chain (D-I3)

A localized member reads, in this order:

1. the session's exact locale;
2. `en`;
3. the member's `@Localized(fallback = …)`, else its class's `@Localized(fallback = …)`;
4. the database's locales (`Database(locales = …)`) in their order;
5. the first language the value has, in key order.

So `de-AT` reads `en` before `de` (no language step, the owner's choice), and a value that exists in one language is
never read as null. Loads and queries share the expression (`Statements.localizedRead`, `Sqlite.localizedRead`; the
last step is a subquery over `jsonb_each_text` or `json_each`, evaluated only when the others are null).
`@Localized` gains `fallback` and `indexed` (the latter for step 5); `new Localized()` stays, so 1.0's binary
interface holds. 1.0.x keeps its chain (the session's locale, then the database's list).

Changed in an existing test: `Phase5Suite` read `fr` as `de` (1.0); it reads `en` now.

## Step 2: any type stored as text (D-I4)

`@Localized` takes any member whose column is text: `String`, an enum, and later WP12's codecs whose column is text;
optional or not. A localized enum's column has no enum check (the jsonb holds its names by locale). Anything else is a
`MappingException`, and `ormValidate` reports it as the new code **ORM008**.

## Step 3: the exact-locale editor

`session.translations(entity): Translations`, one per entity and session, for roots and owned entities:

| Member | Does |
|---|---|
| `activeLocale` | the session's locale (its scope's, else the database's first) |
| `members`, `locales` | the localized members; every locale any of them has a value in |
| `get(member, locale)` | the value in exactly that locale, no fallback |
| `texts(member)` | every value as text, by locale |
| `set(member, locale, value)`, `remove(member, locale)` | an edit; in the session's own locale through the member itself |
| `copyInactive(from)` | every value of `from` outside the session's locale (a draft takes the other languages) |

The stored languages are read with one statement the first time they are asked for (a new entity has none). Edits wait
for the next save of the aggregate, which writes the member's every language in the same statement, under the
aggregate's version: the recordset field of a localized column is now `jsonb` (a string is the session's locale's value
as before, an object every locale's), and the update and insert expressions take an object whole. An edit alone makes
the aggregate changed (its version moves). The session's own locale comes from the member only where the member
changed since it was loaded: a member holds a fallback where its locale has no value, and that must not be written
as the locale's own.

Decision taken here (ordinary design): a whole-column write for an edited member rather than a key-wise merge; the
version guard makes it as safe as the merge (a concurrent save of the root is stale either way, D-I2), and it is one
expression on both databases.

## Step 4: exact-locale query terms

On a localized member, in `where`, `orderBy` and projections, on both databases:

| Term | Means |
|---|---|
| `p.title.in("en")` | the value in exactly `en`, no fallback; NULL where there is none |
| `p.title.exact` | the same in the session's own locale |
| `p.title.defined("fr")` | has a value in `fr` |
| `p.title.missing("fr")` | has none: the missing translations |

They are one new expression, `Expr.InLocale(path, locale)`; a member that is not localized is a `MappingException`.
A named locale is written as a literal, `(r."title" ->> 'de')` on both databases, so that step 5's index serves it
under the ORM's generic plans; `exact` uses the session's locale token.

## Step 5: an index per locale

`@Localized(indexed = true)` gives the member's table an expression index per database locale
(`Database(locales = …)`), named `<table>_<column>_<locale>_idx` on `(<column> ->> '<locale>')`: the expression of
step 4's `in("<locale>")`, so the planner takes it for that term. The schema model keeps the expression as the index's
key text (`IndexDef.columns`, `"title ->> 'de'"`), so its binary interface holds; `Schema.indexKey` renders it,
`Schema.localeKey`/`localeKeyOf` build and parse it. The DDL manager creates and drops these indexes like any other;
its live check reads them back (PostgreSQL: `pg_get_indexdef` per key column, normalized; SQLite: the index's SQL).
`Database.schema` passes the database's locales; a member without `indexed` has none.

## Step 6: the request's locale

`LocaleResolver` (core, no web dependency), after `hibernate-i18n`'s resolver SPI: `current: Option[String]`, `None`
for the database's first.

| Where | How |
|---|---|
| anywhere | `SessionScopes.of(locales, tenant)`: the unit of work's scopes from a resolver |
| JAX-RS | `OrmRest.acceptLanguage(db)`: the request's `Accept-Language` among the database's locales |
| CDI | an application bean of type `LocaleResolver` (request-scoped where it reads the request), used where the application has no `SessionScopes` bean |
| helpers | `LocaleResolver.fixed`, `none`, `acceptLanguage(header, supported)`, `fromAcceptLanguage(() => header, supported)` |

`acceptLanguage` takes the client's tags by weight (`q`; 0 never, `*` nothing), the first supported exactly, else the
first supported locale of the same language (`de-AT` asks, `de` is supported: `de`); with no supported locales the
client's first tag as it is.

## Step 7: the move from `hibernate-i18n` (D-I5)

A recipe, not a run-time mode: `I18nMigration.fromHibernateI18n(id, table, columns, translationTable, idColumn,
tenant)` in the module `ddl` answers a DDL manager `Hook` that folds `hibernate-i18n`'s translation rows
(`<table>_translation`: `page_id`, `locale`, a text column per translated field, `row_version`, the tenant's column)
into the ORM's localized columns, one object of the non-null values by locale per row and member, in one `update`
(`jsonb_object_agg` on PostgreSQL, `json_group_object` on SQLite). A row without any translation keeps its value.

The application runs it once, in the revision whose model adds the localized members; the revision before is the
schema as Hibernate left it, adopted (`adoptExisting`). A member that is not optional is a `not null` column and needs
a backfill for the existing rows, `I18nMigration.emptyObjects(id, table, columns*)` (`{}`); where a row of such a
member has no value in any locale after the fold, the hook refuses and the whole migration rolls back (make the member
optional, or give the rows values first). With `tenant`, a translation row counts only for its own tenant's entity.
The translation table stays; the application drops it in a later revision once the move is checked. The hook's
checksum is its parameters' text, so a changed recipe needs a new id.

Decision taken here (ordinary design): refuse a required member without any value instead of writing `{}`, which
would read as no value at all.

## G2 on every runtime

`conformance` (the program `conformanceCheck` runs on HotSpot, in a native image, on Node.js with WebAssembly and with
sqlite-wasm; the browser page `conformance-browser/web/index.html` runs the same) has a localized member, `CNotice`, and
four lines in both golden files: `de-AT` reads `en` with `de` present, a value only in `fr` read in `de-AT`, an edit of
an inactive locale alone saves and moves the version, read back by the editor, and the exact-locale terms.

## Verification

`Wp2Suite` on PostgreSQL and SQLite:

| Case | Shows |
|---|---|
| the chain | `de-AT` reads `en` with `de` present; a value only in `fr` read in `de-AT`; the database's locales before key order; key order; the member's and the class's fallback; queries resolve the same way |
| text types | an enum and an optional enum, written by locale, read with fallback, queried, removed |
| ORM008 | `@Localized` on an `Int` |
| the editor | exact reads, edits of `fr`, `it`, a removal of `en`, the session's own locale through the member, one statement on PostgreSQL, nothing pending after the save, an edit alone moves the version, a fallback value never written as the active locale's, `copyInactive` into a draft, an owned entity |
| the terms | `in`, `exact`, `defined`, `missing` and their combination, ordering by `in("de")`, a member that is not localized refused |
| the index | derived names and keys; created by the DDL manager in a migration; the live check reads them back (no drift, then a dropped index reported); PostgreSQL's plan for `in("de")` uses the index |
| the request's locale | `acceptLanguage`'s cases; `SessionScopes.of`; JAX-RS's `Accept-Language` reaches the session; a CDI `LocaleResolver` bean |
| the move | translation rows of two tenants folded into a required and an optional member; a required member without any value refuses and rolls back; the fallback chain, the editor and `missing` over the moved values; no drift; not run twice |

## F-C4-9 (2026-12-09, draft 0.65)

Found by the stack's blog laboratory: an entity created in a session and saved in the session's language had an editor
with no stored language afterwards (`locales` empty, `get(active)` none). The editor refreshed its stored languages
only after its own edits, and one made while the entity was new kept the empty map. Now every save that writes the
entity sets the editor's stored languages to what it wrote (or, where they were never read, reads them again from the
row on the next question). `Wp2Suite`, F-C4-9 on PostgreSQL and SQLite: a new entity saved in the session's language
with an editor taken before the save, an editor edit, a second save of the member, a loaded entity changed through
its member; without the fix both fail.
