# WP12: codecs, the converter SPI, JSON columns, members the ORM leaves alone

Draft 0.45, 2026-12-08. The package is in `ORM-1.1-PLAN.md` (WP12; the stack plan's A-O2, the pilot's F-UP1, F-UP4,
F-UP17). The owner was away ("Kläre so viel wie möglich selbst"); the decisions below are mine.

## New column types

| Scala | PostgreSQL | SQLite | Note |
|---|---|---|---|
| `java.time.LocalDateTime` | `timestamp` | text, `yyyy-MM-ddTHH:mm:ss.fffffffff` | D-S2; written with nine digits of fraction so that SQLite's text order is time order; PostgreSQL keeps microseconds |
| `java.time.LocalTime` | `time` | text, `HH:mm:ss.fffffffff` | |
| `java.math.BigDecimal` | `numeric` | exact text | a conversion of Scala's `BigDecimal` codec |
| `Array[Byte]` | `bytea` | text, `\x` and hex | F-UP4; a value: set a new array, a change inside one is not seen |
| `com.anjunar.scalaee.json.Json` | `jsonb` | JSON text | the document itself |
| `String` with `@JsonColumn` | `jsonb` | JSON text | the text must parse; read back as the database renders it |

All of them work in `Option`, in value arrays, as query values, in `sql"…"` arguments (a byte array as its hex form),
and through the DDL manager and the live check on both databases. A `@Generated` `LocalDateTime` defaults to `now()`
(PostgreSQL: the session's time zone, which pgJDBC sets to the JVM's; SQLite: `localtime`).

Large objects (`Deferred[T]`, 3.4) are not built in WP12. The first reading (the stack's one `bytea`, a WebAuthn public
key of a few hundred bytes) missed `Core#Media.data` and `preview_data`, `oid` columns of JPA `@Lob Array[Byte]`
(F-C4-1, found by the coordinator): every load of a medium would read its bytes. They become WP12b, `Deferred[T]`,
before WP18 (`ORM-1.1-PLAN.md`); WP18 moves the large objects into `bytea`.

## The converter SPI

```scala
object SecretConverter extends ColumnConverter[String, String]:
  def toColumn(value: String): String   = Cipher.encrypt(value)
  def fromColumn(stored: String): String = Cipher.decrypt(stored)

@Convert(SecretConverter) val secret = Property(Option.empty[String])
```

* `ColumnConverter[T, C]` (module `api`): a member's type `T` stored as `C`, any type the ORM has a column for. Both
  types come as Reflection `TypeToken`s, so the mapping checks the member against `T` (a `MappingException`, ORM001,
  where they differ) and takes `C`'s codec.
* `@Convert(converter)` on the member names an object: Reflection keeps a stable object as an annotation argument, and
  `ormValidate` sees it at build time like the run time does. JPA's `@Convert(converter = classOf[…])` names a class;
  an object needs no instantiation through Reflection and works on Scala.js.
* An `Option[T]` member is nullable; the converter takes its `T`, `None` is SQL NULL. The stack's converters map `""` to
  NULL; with an `Option` member that is the application's choice, not the converter's.
* A converter to `String` serves a `@Localized` member (each locale's value converted, the fallback chain over the
  stored texts), as the stack's `LexicalDocumentConverter` does for translated fields. A converter to `Json` gives a
  typed value in a `jsonb` column.
* Queries compare stored forms: `toColumn` of the value asked for. An encryption with a random nonce (the stack's
  `CalendarSecretConverter`) therefore never matches in a query, as under Hibernate.

## `@JsonColumn` instead of `@Json`

The architecture (3.6) named the annotation `@Json`. In the package `com.anjunar.scalaee.orm` that name would shadow
`com.anjunar.scalaee.json.Json`, which entity code imports next to `orm.*` (the explicit import would win, and `@Json`
would then name the AST, not an annotation). So it is `@JsonColumn`, on a `String` member; a member of type `Json`
needs no annotation.

## Members the ORM leaves alone (F-UP17)

* `@Transient` on any member: no column, not read, not written, no change (JPA's `@Transient`, 54 in the stack).
* A parameterless `def` is derived and left alone without an annotation (`def signInMethod: String`); before, it was
  refused as "a plain member is not mapped". A `var` holding a property is still ORM004, a plain `val` without
  `@Embedded` or `@Transient` still refused: both are more likely mistakes than intent.

## Gates

* `pocTests`, `Wp12Suite` on PostgreSQL and SQLite: the schema's types, every codec's round trip (microsecond times,
  a 30-digit `numeric`, bytes over the full range, nested JSON), the converter's stored form, a localized converted
  member across two locales, changes of each kind seen and equal values not, an ignored member that is no change,
  queries on each kind, the refusals, `ormValidate`, the catalogue diff and the DDL manager's create and live check.
* G2: three `codecs:` lines on all seven runtimes (`conformance/golden.txt`, `golden-sqlite.txt`).
* The user pilot: `created`, `modified`, `FlowToken.expiresAt`, `usedAt` and the worker's clock are `LocalDateTime`,
  `timestamp` as in the application; `WebAuthnCredential.publicKey` is `Array[Byte]`, `bytea`; `def signInMethod`
  without parentheses. F-UP1, F-UP4 and F-UP17 are closed (`pilot/README.md`).
