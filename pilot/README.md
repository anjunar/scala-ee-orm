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
