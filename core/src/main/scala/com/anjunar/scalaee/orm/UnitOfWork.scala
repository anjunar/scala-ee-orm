package com.anjunar.scalaee.orm

/** Where the tenant, the locale and the space of the current request or job come from (docs/uow/design.md 3): the application
  * supplies one, and every integration that opens a session asks it, once per unit of work.
  */
trait SessionScopes:
  /** The tenant, locale and space of the current request or job. */
  def current: SessionScope

object SessionScopes:
  /** Always `scope`: an application without tenants, or a job. */
  def fixed(scope: SessionScope = SessionScope()): SessionScopes = new SessionScopes:
    def current: SessionScope = scope

  /** The scope of a [[LocaleResolver]]'s locale and `tenant`'s tenant, asked each time (1.1, WP2). */
  def of(locales: LocaleResolver, tenant: () => Option[String] = () => None): SessionScopes = new SessionScopes:
    def current: SessionScope = SessionScope(tenant = tenant(), locale = locales.current)

  /** The same with `space`'s space of that tenant (2.1, 8.1.1). */
  def of(locales: LocaleResolver, tenant: () => Option[String], space: () => Option[java.util.UUID]): SessionScopes = new SessionScopes:
    def current: SessionScope = SessionScope(tenant = tenant(), locale = locales.current, space = space())

/** How a request's unit of work uses its session (design 4). */
enum WorkMode:
  /** A read-only session, no transaction: each load one atomic statement (GET, HEAD). */
  case Read

  /** A read-only transaction at `isolation` until the unit ends: one snapshot for every read. */
  case ConsistentRead(isolation: Isolation = Isolation.RepeatableRead)

  /** A transaction until [[UnitOfWork.beforeBody]] (POST, PUT, PATCH, DELETE). `RequiresNew` means the same here. */
  case Write(options: TransactionOptions = TransactionOptions())

object WorkMode:
  /** By the HTTP method (design 4): `GET`, `HEAD` and `OPTIONS` read, every other writes. */
  def byMethod(method: String): WorkMode = method.toUpperCase(java.util.Locale.ROOT) match
    case "GET" | "HEAD" | "OPTIONS" => Read
    case _                          => Write()

/** The unit of work of one request or job (design 4), shared by the integrations (the servlet filter, the REST
  * provider, CDI): the session opens at once, read-only unless the mode writes, with the mode's transaction.
  *
  * {{{
  * val unit = new UnitOfWork(db, scopes.current, WorkMode.byMethod(method))
  * try
  *   val result = handle(unit.session)
  *   unit.beforeBody(failed = status >= 400)   // a write commits here, or rolls back
  *   writeBody(result)                          // lazy loads still run through the session
  * finally unit.end()
  * }}}
  *
  * A unit belongs to one request: it may move between threads with the request, never be used by two at once.
  */
final class UnitOfWork(val db: Database, val scope: SessionScope, val mode: WorkMode):
  private val writes = mode.isInstanceOf[WorkMode.Write]

  /** The unit's session: read-only unless the mode is `Write`. */
  val session: Session = db.openSession(readOnly = !writes, scope = scope)

  private var phase = 0 // 0 the method runs, 1 before the body done, 2 ended
  private[orm] var cell: UnitOfWork.Cell | Null = null // where this thread holds the unit (UnitOfWork.current)

  try
    mode match
      case WorkMode.Read                  => ()
      case WorkMode.ConsistentRead(level) => session.openTransaction(TransactionOptions(readOnly = true, isolation = Some(level)))
      case WorkMode.Write(options)        => session.openTransaction(options.copy(propagation = Propagation.Required))
    UnitOfWork.opened(this)
    db.unitOpened(this)
  catch
    case t: Throwable =>
      UnitOfWork.ending(this)
      try if session.inTransaction then session.endTransaction(commit = false, null)
      catch case u: Throwable => t.addSuppressed(u)
      finally session.close()
      throw t

  /** The method returned (or failed, or answered an error status): a `Write` commits, or rolls back when `failed`.
    * A failing commit throws (`CommitUnknown` when its outcome is unknown); the caller turns it into the response.
    * Other modes do nothing. Called once; a second call is an `IllegalStateException`.
    */
  def beforeBody(failed: Boolean): Unit =
    if phase != 0 then throw new IllegalStateException(if phase == 1 then "beforeBody ran already" else "the unit of work has ended")
    phase = 1
    if writes && session.inTransaction then session.endTransaction(commit = !failed, null)

  /** After the body, also when writing it failed: ends a read's transaction (rolled back, it wrote nothing), rolls back
    * a `Write` whose `beforeBody` never ran, and closes the session. Idempotent.
    */
  def end(): Unit =
    if phase != 2 then
      phase = 2
      UnitOfWork.ending(this)
      try if session.inTransaction then session.endTransaction(commit = false, null)
      finally session.close()

  /** Whether [[end]] ran. */
  def ended: Boolean = phase == 2

object UnitOfWork:
  /** What a thread holds: the unit until it ends, then nothing (the ended unit's session is not kept alive), and the
    * unit the thread had before.
    */
  private[orm] final class Cell(var unit: UnitOfWork | Null, val previous: Cell | Null)
  private val onThread = new ThreadLocal[Cell | Null]

  /** The unit of work of `db` that this thread opened and that has not ended (1.1, A-O14), whichever integration opened
    * it (`OrmFilter`, `OrmUnitOfWork`, or the application). For code the request reaches without its context, such as
    * JAX-RS's `EntityLoader` behind a path parameter; with CDI, `CurrentSession` answers the same unit. A unit that
    * moved to another thread with an asynchronous request is not found on the new one.
    */
  def current(db: Database): Option[UnitOfWork] =
    var c = onThread.get
    var found: UnitOfWork | Null = null
    while found == null && c != null do
      val u = c.nn.unit
      if u != null && (u.nn.db eq db) && !u.nn.ended then found = u
      c = c.nn.previous
    Option(found).map(_.nn)

  private def opened(u: UnitOfWork): Unit =
    val c = new Cell(u, onThread.get)
    u.cell = c
    onThread.set(c)

  private def ending(u: UnitOfWork): Unit =
    val c = u.cell
    if c != null then
      c.nn.unit = null
      if onThread.get eq c then onThread.set(c.nn.previous)
