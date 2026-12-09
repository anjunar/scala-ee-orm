# The pilot of phase 5: the gallery of anjunar-stack

The owner's decision 1 of 14.2: the pilot is a **copy** of one bounded context of the application, ported to the ORM,
with a patch that shows the difference. The application's repository (`anjunar/anjunar-stack`, HEAD `52314401` when
copied) is not touched.

The context is `features/gallery` (domain module): pictures in collections, with typed, localized metadata fields. It
uses every feature phase 5 adds, and none of the application's features the ORM does not have:

| The application (Hibernate 7, Jakarta Persistence) | The pilot (Scala EE ORM) |
|---|---|
| `AbstractEntity`'s `@TenantId tenant` (Hibernate's multi-tenancy) | `@TenantScoped` on the mapped superclass (8.1) |
| `@Localized(defaultLocale = "de", fallbackLocale = "en")` and `@Translation` (anjunar's hibernate-i18n) | `@Localized` members, `Database(locales = Seq("de", "en"))` (8.2) |
| `@Inheritance(SINGLE_TABLE)`, `@DiscriminatorColumn("field_type")`, `@DiscriminatorValue` | `@Discriminator(column = "field_type")` on the base, `@Discriminator("text")` on each variant (3.5) |
| `@OneToMany(mappedBy = "owner", cascade = ALL, orphanRemoval = true) @OrderBy("position")` | `ListProperty[GalleryField]`: an owned list (3.1), its `position` the ORM's |
| `@ManyToOne(fetch = LAZY) image: Media` | `Ref[Media]` (3.2) |
| `@SchemaId` of anjunar's hibernate-ddl | `@SchemaId` (9), the same ids |
| `@Table(indexes = …)` | `@Index` on `collection` |
| JPQL `countPublished`, `forMedia`, `referencesMedia`, `publishedPages`; the criteria query `list`; `GallerySearch`'s sort and predicate providers | queries of 7 (`GalleryImage` object, `GallerySearch.query`) |

## Files

* `gallery/original/` — the application's files as copied, unchanged.
* `gallery/src/main/scala/…/gallery/` — the port, one file per original file, same names.
* `gallery/gallery.patch` — `diff -u` of each original file against its port.
* `gallery/src/test/scala/…/GalleryPilotSuite.scala` — the pilot against the laboratory (`sbt --server "pilotGallery/test"`,
  database `orm_pilot`): the application's queries per tenant, a picture with its three kinds of fields in two locales,
  the schema with the application's table names and stable ids.

## What the port changed beyond the mapping

* **The field's label** is one localized member of the base. The application declares it on each subclass, with a
  distinct name (`textLabel`, `booleanLabel`, `numberLabel`), because its I18n runtime cannot share an inherited
  translated member, and Hibernate's formulas collided. The ORM has neither limit. The column stays `label`; its stable id
  is the text field's (`6ba51ec7`); the two others' ids are gone, and the schema module would see their columns as one.
* **The field's `owner` and `position`** members are gone: an owned list holds its elements, and the list's order is
  the `position` column (3.1). The column names are the same (`gallery_image_id`, `position`).
* **`Media`** is a stand-in with the members the gallery reads (`name`, `contentType`, `thumbnail`); the media feature
  is another bounded context and stays out of the pilot.
* **Bean Validation** (`@NotBlank`, `@Size`, `@Pattern`, `@Digits`, `@ValidGalleryImage`) is left out: Scala EE
  Validation's constraints come through the ORM's `Validator` SPI (8.3, module `validation`) and are its own pilot.
* **`modified`** is a plain member; Hibernate's `@UpdateTimestamp` has no counterpart in 1.0 (a save observer or the
  application sets it).

## What waits

* **The REST endpoints** (`GalleryProcess`'s create and update through the JSON mapper): the picture's `image` is a
  `Ref[Media]` in the document, which needs the mapper's reference SPI, **XR-O4** (ARCHITECTURE 14.1). Reading works
  with `OrmJson.ref` today (the id is written); writing a reference from a document waits for XR-O4. Not needed for
  the ORM's 1.0: the owner decided on 2026-12-08 that XR-O4 comes after 1.0, in the mapper's 1.1 (ARCHITECTURE 14.2
  point 13), so these endpoints wait for the mapper's 1.1.
* **The process engine** (`GalleryProcess`, `GalleryRules`, `GalleryEditing`) belongs to the application's platform,
  not to the ORM.

# The second pilot (A-O7): the user feature of anjunar-stack

The stack plan's A-O7 (`ANJUNAR-STACK-PLAN.md`, Q-AS9, decided 2026-12-08): a second pilot on a hard feature before
the ORM's 1.1 additions are fixed. The context is `features/user` (domain module) with the two platform classes it
stands on, copied from `anjunar/anjunar-stack` at HEAD `52314401`; the application is not touched. It has what the
gallery did not: inheritance under an owned collection, many-to-many, pessimistic locks, a worker with batches in
transactions of their own, `LocalDateTime`, bulk updates on secrets that must be redeemed once.

The pilot ports what the ORM has today and works around the rest, each workaround marked with its finding. Every
finding names the plan item that removes it; the pilot is run again when those items are built.

## Files

* `user/original/` — the application's files as copied, unchanged: the feature's entities, `UserAdministration`,
  `RegistrationRetention`, `security/` (flow tokens, the retention worker) and `platform/` (`AbstractGlobalEntity`,
  `AbstractEntity`, `TenantTransaction`).
* `user/src/main/scala/…/user/` — the port, one file per original file, same names and folders; besides them
  `platform/Media.scala` (a stand-in of another bounded context) and `platform/Rows.scala` (reading `Session.rows`).
* `user/user.patch` — `diff -u` of each original file against its port.
* `user/src/test/scala/…/UserPilotSuite.scala` — the pilot against the laboratory (`sbt --server "pilotUser/testFull"`,
  database `orm_pilot_user`), six tests: the aggregate (an account with profile, address, two addresses and credentials
  of three kinds), the application's queries in three sites, the administration under locks (the role row held against
  another connection's `for update nowait`), flow tokens (redeemed once, expired, revoked, per site), the retention
  worker (dry run, an account protected by another feature's restrictive key, deletion with its owned rows and tokens),
  and the schema.

## How it maps

| The application (Hibernate 7) | The pilot (Scala EE ORM) |
|---|---|
| `User` with `@OneToOne(cascade = ALL)` info and address, `@OneToMany(mappedBy, orphanRemoval)` e-mails, each with `@OneToMany` credentials | One aggregate: `User` (root) owns `Property[Option[UserInfo]]`, `Property[Option[Address]]`, `SetProperty[EMail]`; each `EMail` owns `SetProperty[Credential]` (3.1 rule 4) |
| `@Inheritance(SINGLE_TABLE)`, `@DiscriminatorColumn("dtype")`, three `@DiscriminatorValue`s | `@Discriminator(column = "dtype")` on the owned base, the simple names as values (3.5) |
| `Role`, `FlowToken`, `Media` | Roots of their own; `FlowToken.user` and `User.image` are `Ref`s (3.2) |
| `@TenantId tenant` of `AbstractEntity` | `@TenantScoped` on the stand-in; every table of the aggregate has the column (8.1) |
| `em.find(…, PESSIMISTIC_WRITE)`, `em.lock(user, …)` | `s.get[User](id, lock = true)` in a transaction (4.5) |
| `TenantTransaction(transactions, tenant)(em)(work)` | `db.sessionIn(SessionScope(Some(tenant)))` and `Session.transaction` |
| JPQL with `join fetch` and entity graphs | Queries of 7 and loads on access (Q-O7); no fetch plans |
| JPQL bulk `update … set usedAt` and `delete … where id in` | `s.update[FlowToken].set(…).where(…).execute()`, `s.deleteWhere` (7.3) |
| `@SchemaId` of anjunar's hibernate-ddl | `@SchemaId`, the same ids |

## Findings

| Id | What the pilot met | Workaround in the pilot | Removed by |
|---|---|---|---|
| F-UP1 | No `LocalDateTime` (8 members, the worker's clock) | Closed by WP12 (1.1, `docs/wp12/report.md`): `LocalDateTime`, `timestamp` as in the application | A-O2; the data move A-O6 |
| F-UP2 | Many-to-many: `SetProperty[Ref[Role]]` was refused ("no array element type": the reference codec is nullable), no link table | Closed by WP11 (1.1, `docs/wp11/report.md`): `SetProperty[Ref[Role]]` in the application's join tables by `@JoinTable`; the role ids are gone | A-O1 |
| F-UP3 | **New:** `FlowToken.credential` references an entity that another aggregate owns; a `Ref` points at roots only (3.2) | `Ref[User]` plus the credential's id as a plain `uuid` without a foreign key; deletes of the credential no longer reach the tokens by the database | Not in the plan: a decision (see below). **Done** (WP19, D-S1): `@References(classOf[Credential])`, the application's key |
| F-UP4 | No `bytea` (`WebAuthnCredential.publicKey: Array[Byte]`) | Closed by WP12: `Array[Byte]`, `bytea` | A-O2 |
| F-UP5 | No lifecycle callbacks (`@PrePersist`/`@PreUpdate` keep `nickNameKey` and `modified`); `created` cannot be set by the application, only aged in SQL | Closed by WP14 (1.1, `docs/wp14/report.md`): `AbstractGlobalEntity` is a `BeforeSave` that sets `modified`, `User` adds its key; `Saving` is gone. `created` stays the database's | A-O5 |
| F-UP6 | No unique keys (`uq_user_tenant_nick_name_key`, `uq_email_tenant_value`, `uq_role_tenant_name`, three on credentials), no composite index (`purpose, secret_hash`); a unique index added by hand is drift: `UNSAFE drop index` | Closed by WP13 (1.1, `docs/wp13/report.md`): the six keys by `@Unique` (a `GoogleCredential` stand-in for the Google subject), FlowToken's indexes by a class `@Index`, the lengths by `@Column(length = …)`; an operator's index is no drift with `extraIndexes`/`keepExtraIndexes` | A-O4 |
| F-UP7 | The stable ids of `id` and `version` (`0060340f`, `00917c88`) have no member to sit on: they are the ORM's | Closed by WP13: `@SchemaIds(id = "0060340f", version = "00917c88")` on `AbstractGlobalEntity` | A-O11 |
| F-UP8 | **New:** an owned table's key to its owner is named after the owner's class: `e_mail_id`, the application's is `email_id`; it cannot be set | None | A-O11 (a `@Column` on the collection names it), or A-O6 renames. **Done** (WP19): `@Column("email_id")` on `EMail.credentials` |
| F-UP9 | Query language: no discriminator condition (`type(c) in (…)`), no array membership (`= any(…)`) or emptiness (`is empty`), no `trim`, no path into a variant's member below an owned collection | `raw(sql"…")` on the root's alias and `sql"…".from[User]` (D4) | A-O8 |
| F-UP10 | A query cannot lock (`em.lock(Role.query(…), PESSIMISTIC_WRITE)`) | Find the id, then a locking `get`: three statements instead of one | A-O8 |
| F-UP11 | **Fixed here:** `sql"…".from[T]` (WP1, D4) shadowed the root's table only; an owned table (`Core#Credential`) was read across sites, and an undeclared `sql"…"` naming it was not refused | `Database.aggregateTables`: every table of a declared aggregate is shadowed and checked; the pilot's `WebAuthnCredential.registered` and the refusal show it | WP1 (done) |
| F-UP12 | **New:** an owned entity has no query of its own (`EMail.findCanonical`, `PasswordCredential.uniqueForReset`): the accounts that hold it, then the entity in each | `exists(lower(u.emails.each.value.col) === key)`, then in memory | A-O8 (a projection of an owned element with its root), or accepted. **Done** (WP15 step 4): `s.elements[User, EMail](_.emails).where(…).list` |
| F-UP13 | Back-pointers (`EMail.user`, `Address.user`, `UserInfo.user`, `Credential.email`) are gone | Code passes the account along (`(User, EMail)` pairs) | `@Owner`, 14.3 (WP6) |
| F-UP14 | **New:** `sql"…"` fragments do not compose (a condition added on a branch), and a table named at run time is no declared source | `concat` by hand; `Fragment(Seq(…), …)` for the catalogue's table names | A-O8 (`Fragment ++`), A-O11 |
| F-UP15 | The owned to-one's key sits in the child (`Core#UserInfo.user_id`); the application keeps `info_id` and `address_id` in `Core#User` | None | A-O6 (the data move) |
| F-UP16 | No second-level cache (`@Cacheable` on `User` and `Role`, query cache hints) | None; loads go to the database | Not planned; a measurement on the stack decides |
| F-UP17 | **New:** a parameterless `def` in an entity (`def signInMethod: String`) is read as a plain member and refused, "a plain member is not mapped" | Closed by WP12: a parameterless `def` is left alone, `@Transient` too | A-O2 (members the ORM ignores) |

What held without a workaround: the aggregate of three levels with an owned hierarchy, variants' columns nullable by
themselves (the application's comments on `password` and the boxed `Long`s are the ORM's rule), `Ref` paths in queries
(`u.image.get.get.thumbnail.get.get.id`), the per-site separation of every query, the locking load and the row it
holds, bulk updates that redeem a secret once, `ON DELETE CASCADE` of the owned rows when the retention deletes an
account, a restrictive foreign key of another feature protecting an account, and the stable ids of every table and
member that is still there.

## Decision for the owner from this pilot

**F-UP3, a reference into another aggregate's owned entity.** The application's `FlowToken` points at a credential, and
the credential lives in the account's aggregate. Options:
1. A `Ref` stays root-only; such a reference is the root's `Ref` plus the owned entity's id, without a foreign key
   (what the pilot does). Deleting a credential leaves its tokens; code removes them (`removeForCredentials`).
2. A `Ref` may point at an owned entity (`Ref[Credential]`): a foreign key into the owned table, loading its root.
   It costs the rule "an aggregate is reached through its root" and a second form of `Ref`.
3. Like 1, plus an optional foreign key for such an id (`@References[Credential]`), `on delete cascade` or restrict,
   without loading through it.

Recommendation: **3**. The database keeps the tokens consistent, as today, and the aggregate rule stays.

## What waits

* The REST endpoints, the JSON mapper's schemas (`User.Schema`, `EMail.Schema`, rules), `OwnerProvider`: the mapper
  and the application's platform, not the ORM.
* `EntityView`, `ManagedProperty` (`User.storedViews`, `releaseVisibility`): another context of the platform.
* The rest of `security/` (passkeys, OAuth, takeover, sessions): services over the same entities; nothing in them
  needs more of the ORM than the queries ported here.
* The retention worker's scheduling, CDI and mail: the application's platform; the pilot runs its `runTenant`.
