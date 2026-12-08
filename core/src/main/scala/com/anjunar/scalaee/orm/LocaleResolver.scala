package com.anjunar.scalaee.orm

/** Where the locale of the current request or job comes from (1.1, WP2, after `hibernate-i18n`'s resolver SPI): the
  * session of a unit of work reads and writes localized members in it (8.2). No web dependency: an integration asks
  * the request for it, or the application supplies its own (a user's setting, a job's argument).
  *
  * With CDI, an application bean of this type (request-scoped where it reads the request) is used where the
  * application has no `SessionScopes` bean; in JAX-RS, `OrmRest.acceptLanguage(db)`; anywhere,
  * [[SessionScopes.of]].
  */
trait LocaleResolver:
  /** The locale of the current request or job; `None` for the database's first. */
  def current: Option[String]

object LocaleResolver:
  /** Always `locale`. */
  def fixed(locale: String): LocaleResolver = new LocaleResolver:
    def current: Option[String] = Some(locale)

  /** Never a locale: the database's first. */
  val none: LocaleResolver = new LocaleResolver:
    def current: Option[String] = None

  /** The locale an HTTP `Accept-Language` header asks for among `supported` (the database's locales): the client's
    * tags by their weight (`q`, 1 where none; 0 never), the first that is supported exactly, else the first supported
    * locale of the same language (`de-AT` asks, `de` is supported: `de`). Where `supported` is empty, the client's
    * first tag as it is. `None` where nothing fits or there is no header; `*` fits nothing.
    */
  def acceptLanguage(header: String | Null, supported: Seq[String]): Option[String] =
    if header == null then None
    else
      val tags = header.nn.split(',').toVector.zipWithIndex.flatMap { (part, i) =>
        val fields = part.trim.split(';').map(_.trim)
        val tag    = fields.head
        val q      = fields.drop(1).collectFirst { case f if f.startsWith("q=") => f.drop(2).toDoubleOption.getOrElse(0.0) }.getOrElse(1.0)
        if tag.isEmpty || tag == "*" || q <= 0 then None else Some((tag, q, i))
      }.sortBy((_, q, i) => (-q, i)).map(_._1)
      def language(t: String) = t.takeWhile(c => c != '-' && c != '_').toLowerCase(java.util.Locale.ROOT)
      if supported.isEmpty then tags.headOption
      else
        tags.iterator.flatMap { t =>
          supported.find(_.equalsIgnoreCase(t)).orElse(supported.find(s => language(s) == language(t)))
        }.nextOption()

  /** A resolver that asks `header` for the request's `Accept-Language` each time, among `supported`. */
  def fromAcceptLanguage(header: () => String | Null, supported: Seq[String]): LocaleResolver = new LocaleResolver:
    def current: Option[String] = acceptLanguage(header(), supported)
