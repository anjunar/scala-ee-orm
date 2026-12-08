package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

// WP2 (docs/wp2/report.md): i18n in the core after hibernate-i18n.

/** Localized members without and with a member's fallback language (D-I3). */
final class Notice extends Root:
  @Localized val text                     = Property("")
  @Localized(fallback = "it") val motto   = Property(Option.empty[String])

/** A class's fallback language for its localized members (D-I3). */
@Localized(fallback = "it")
final class Poster extends Root:
  @Localized val text = Property("")

/** An enum stored as text, localized (D-I4). */
enum Tone:
  case Formal, Casual

/** Localized members of other text types (D-I4). */
final class Greeting extends Root:
  @Localized val tone     = Property(Tone.Formal)
  @Localized val fallback = Property(Option.empty[Tone])

/** An aggregate whose owned entities have localized members (the editor on an owned entity, WP2). */
final class Leaflet extends Root:
  val pages = com.anjunar.scalaee.property.ListProperty[LeafletPage]()

final class LeafletPage extends Entity:
  @Localized val caption = Property("")

/** The index per locale (WP2 step 5): first without it, then with it, one table. */
@Table("wp2_headline") @SchemaId("wp2.headline")
final class HeadlineV1 extends Root:
  @Localized val title = Property("")

@Table("wp2_headline") @SchemaId("wp2.headline")
final class HeadlineV2 extends Root:
  @Localized(indexed = true) val title = Property("")

/** The move from `hibernate-i18n` (WP2 step 7): the table as Hibernate left it (its translated fields live in
  * `wp2_article_translation`), then with the ORM's localized members.
  */
@Table("wp2_article") @SchemaId("wp2.article") @TenantScoped
final class ArticleV1 extends Root:
  val slug = Property("")

@Table("wp2_article") @SchemaId("wp2.article") @TenantScoped
final class ArticleV2 extends Root:
  val slug                 = Property("")
  @Localized val title     = Property("")
  @Localized val summary   = Property(Option.empty[String])
