# E-O8: how the existing application uses Hibernate

A text survey of the owner's current stack on 3 December 2026 (Hibernate 7.4.10, about 197 entities). The counts come
from searches over the sources, not from the Hibernate metamodel: read them as orders of magnitude.

## Mapping

| What | Count |
|---|---|
| Entities | about 197 |
| `@ManyToOne`, all lazy | 156 |
| `@OneToMany`, owned, `cascade = ALL` with `orphanRemoval` | 45 |
| `@OneToOne` | 11 |
| `@ManyToMany` through join tables | 6 |
| `@ElementCollection`, ordered lists | 10 |
| `@OrderBy` / `@OrderColumn` | 41 / 9 |
| Inheritance | 6 `SINGLE_TABLE` hierarchies; a `@MappedSuperclass` family of 28 entities |
| Not used | Embeddables, composite keys, generated identifiers, `Option` fields |

Identifiers are UUIDs assigned by the client. Every entity has `@Version var version: Long = -1L`, and "new" is
`version == -1`. Created and modified timestamps sit in the base class.

## Queries

| What | Count |
|---|---|
| JPQL strings (join fetch, group by, `case when`, union, subqueries, `not exists`) | 413 |
| Bulk JPQL statements | 44 |
| Named entity graphs / subgraphs | 38 / 73 |
| `@EntityGraph("….full")`-style uses, for fetching and for the JSON shape | about 230 |

A criteria-based search framework adds count queries, offset paging and `pg_trgm`'s `similarity()`. Lists are served
by DTO projections.

## Sessions, transactions, concurrency

* A request-scoped `EntityManager`, bound to tenant and locale, passed as `using EntityManager` in 383 places.
* A filter opens a transaction per request (open session in view).
* `PESSIMISTIC_WRITE` in 53 places. Optimistic updates check the version the client sent and then force an
  increment.
* An Infinispan entity cache for a few entities.

## Tenant, locale, schema

* `@TenantId` as a discriminator column; no row-level security.
* Translations: `@Localized` and `@Translation`, a translation table per entity, `coalesce` fallback, one locale per
  session.
* Schema evolution from the mapping metadata with stable `@SchemaId`s (1,583 uses), applied at start-up; no migration
  files.

## JSON and the browser

* The JSON mapper merges incoming JSON into managed entities, which it obtains through an `EntityLoader`; that loader
  is also the authorisation boundary. Changes are prepared first and applied second.
* The browser's models are separate classes that mirror the entities, built from `Property` fields.
