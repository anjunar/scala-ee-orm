package com.anjunar.scalaee.orm.node

import scala.collection.mutable
import scala.concurrent.duration.*
import scala.scalajs.LinkingInfo
import scala.scalajs.js
import scala.scalajs.js.annotation.JSImport
import scala.scalajs.js.wasm.JSPI.allowOrphanJSAwait

import com.anjunar.scalaee.orm.core.Background
import com.anjunar.scalaee.orm.spi.{ConnectionSource, DbConnection, NotificationListener, Notifications, PostgresVersion, SqlFailure, Waits}

@js.native
@JSImport("pg", JSImport.Default)
private object Pg extends js.Object:
  val Pool: js.Dynamic   = js.native
  val Client: js.Dynamic = js.native

/** The connection source over node-postgres (docs/ARCHITECTURE.md 10.1, `scala-ee-orm-node`): the same direct-style
  * `Session` as on the JVM, on Node.js linked to WebAssembly with JSPI (Q-O5). Every call waits for the driver's promise
  * with an orphan `js.await`, which suspends the running turn (a `js.async` block below the request, Servlet 7.1) while
  * the event loop goes on. A program linked to JavaScript cannot wait: there every call fails (10.1, fourth row). Each
  * wait runs inside `spi.Waits`' interceptors (1.1): `scala-ee-orm-servlet` registers Servlet's `Suspension`, so that
  * CDI's contexts are unbound while a request waits for the database (P4-F1).
  *
  * As `JdbcSource`: a pool of connections that use the generic plan of every statement from its first execution
  * (5.5 point 3, E-O19), statements prepared once per connection (a name per text), parameters sent as text and cast in
  * the statement, the first column of every row read as text (no type parsing: the ORM decodes the JSON itself).
  *
  * `config` is node-postgres's pool configuration (`connectionString`, `max`, …). A server older than PostgreSQL 15 is
  * refused when the first connection is leased (`PostgresVersion`).
  */
final class NodePgSource(config: js.Dictionary[js.Any]) extends ConnectionSource, Notifications:
  if !config.contains("options") then config("options") = "-c plan_cache_mode=force_generic_plan"
  private val pool  = js.Dynamic.newInstance(Pg.Pool)(config)
  private val names = mutable.HashMap.empty[String, String]

  // node-postgres tells of a lost connection (the database's restart, a closed socket) by an 'error' event, and Node ends
  // a process in which nobody hears it. The pool has dropped an idle connection by then and opens a new one for the next
  // lease; a leased one's next statement fails as 08006. So there is nothing left to do here but to hear the event.
  private val lost: js.Function1[js.Any, Unit] = _ => ()
  pool.on("error", lost)
  pool.on("connect", ((client: js.Dynamic) => { client.on("error", lost); () }): js.Function1[js.Dynamic, Unit])

  /** No type parsing: every value as PostgreSQL's text. */
  private val rawTypes = js.Dynamic.literal(getTypeParser = ((_: js.Any, _: js.Any) => ((v: js.Any) => v): js.Function1[js.Any, js.Any]): js.Function2[js.Any, js.Any, js.Function1[js.Any, js.Any]])

  // A live query's run belongs to no request, so it needs a turn of its own to wait in (8.5).
  LinkingInfo.linkTimeIf(LinkingInfo.isWebAssembly)(Waits.startWith(NodePgSource.turn))(())

  // the server's major version, asked on the first connection (node-postgres does not keep what the server announces)
  private var server = 0

  def lease(): DbConnection =
    val c = new Leased(NodePgSource.await(pool.connect().asInstanceOf[js.Promise[js.Dynamic]]))
    if server == 0 then
      try
        val major = PostgresVersion.major(c.query("show server_version_num", Nil).head.nn)
        PostgresVersion.check(major)
        server = major
      catch
        case t: Throwable =>
          c.release(true)
          throw t
    c

  override def close(): Unit = NodePgSource.await(pool.end().asInstanceOf[js.Promise[Unit]])

  /** Listens with a client of its own beside the pool. It suspends nothing, so a program linked to JavaScript can too. */
  def listen(channel: String, listener: NotificationListener): AutoCloseable = new Listening(channel, listener)

  private final class Listening(channel: String, listener: NotificationListener) extends AutoCloseable:
    private var closed                      = false
    private var failures                    = 0
    private var current: js.Dynamic | Null  = null
    connect()

    def close(): Unit =
      closed = true
      if current != null then end(current.nn)

    private def end(client: js.Dynamic): Unit = NodePgSource.settled(client.end())((_, _) => ())

    private def connect(): Unit =
      val client = js.Dynamic.newInstance(Pg.Client)(js.Object.assign(js.Object(), config.asInstanceOf[js.Object], js.Dynamic.literal(keepAlive = true)))
      var over   = false
      current = client
      def gone(why: js.Any): Unit =
        if !over then
          over = true
          end(client)
          if !closed then
            failures += 1
            listener.lost(NodePgSource.failure(js.JavaScriptException(why)))
            Background.after(math.min(30, 1 << math.min(failures - 1, 5)).seconds)(() => if !closed then connect())
      // a connection cut without a word looks like silence, so it is asked now and then whether it is still there
      def watch(): Unit =
        Background.after(NodePgSource.ListenSilence) { () =>
          if !over && !closed then
            var answered = false
            Background.after(5.seconds)(() => if !answered then gone(js.Error("the connection that listens does not answer any more")))
            NodePgSource.settled(client.query("select 1")) { (_, why) =>
              answered = true
              why match
                case Some(w) => gone(w)
                case None    => watch()
            }
        }
      client.on("error", ((why: js.Any) => gone(why)): js.Function1[js.Any, Unit])
      client.on("end", (() => gone(js.Error("the connection that listens was ended"))): js.Function0[Unit])
      client.on("notification", ((n: js.Dynamic) => if !closed then listener.heard(n.payload.toString)): js.Function1[js.Dynamic, Unit])
      NodePgSource.settled(client.connect()) {
        case (_, Some(why)) => gone(why)
        case _ =>
          NodePgSource.settled(client.query("listen \"" + channel.replace("\"", "\"\"") + "\"")) {
            case (_, Some(why)) => gone(why)
            case _ =>
              failures = 0
              if !closed then
                listener.began()
                watch()
          }
      }

  private def nameOf(sql: String): js.UndefOr[String] =
    val head = sql.dropWhile(_.isWhitespace).take(6).toLowerCase
    if head == "select" || head == "insert" || head == "update" || head == "delete" || head.startsWith("with") then
      names.getOrElseUpdate(sql, s"orm_${names.size}")
    else js.undefined

  private final class Leased(client: js.Dynamic) extends DbConnection:
    private var released = false

    private def run(sql: String, parameters: Seq[String]): js.Array[js.Array[js.Any]] =
      val q = js.Dynamic.literal(text = sql, values = js.Array(parameters.map(p => p: js.Any)*), rowMode = "array",
        types = rawTypes)
      nameOf(sql).foreach(n => q.name = n)
      try NodePgSource.await(client.query(q).asInstanceOf[js.Promise[js.Dynamic]]).rows.asInstanceOf[js.Array[js.Array[js.Any]]]
      catch case e: js.JavaScriptException => throw NodePgSource.failure(e)

    def query(sql: String, parameters: Seq[String]): Vector[String | Null] =
      val rows = run(sql, parameters)
      if js.isUndefined(rows) then Vector.empty
      else rows.iterator.map(r => if r.length == 0 || r(0) == null then null else r(0).toString).toVector

    def begin(): Unit = run("begin", Nil)
    def commit(): Unit =
      try run("commit", Nil)
      catch case f: SqlFailure if f.sqlState.startsWith("08") => throw new SqlFailure(f.sqlState, f.constraint, f.getMessage, f, lostDuringCommit = true)
    def rollback(): Unit = run("rollback", Nil)

    override def serverVersion: Int = server

    def release(broken: Boolean): Unit =
      if released then throw new IllegalStateException("released twice")
      released = true
      if broken then client.release(true) else client.release()

object NodePgSource:
  /** A pool for `connectionString` (`postgres://user@host:port/db`), at most `max` connections. */
  def apply(connectionString: String, max: Int = 8): NodePgSource =
    new NodePgSource(js.Dictionary[js.Any]("connectionString" -> connectionString, "max" -> max))

  /** Whether this program can wait for the database: linked to WebAssembly with JSPI. */
  def available: Boolean = LinkingInfo.isWebAssembly

  /** Runs `task` as a turn that can wait. */
  private def turn(task: () => Unit): Unit =
    js.async {
      task()
      () // `js.async(task())` alone hands the function itself on, which the compiler (3.9.0) cannot take
    }: Unit

  /** How long a connection that listens may be silent before it is asked whether it is still there. */
  private val ListenSilence = 20.seconds

  /** Hears how `promise` ends: its value, or what it failed with. */
  private def settled(promise: js.Dynamic)(ended: (js.Any, Option[js.Any]) => Unit): Unit =
    val ok: js.Function1[js.Any, Unit]  = v => ended(v, None)
    val not: js.Function1[js.Any, Unit] = e => ended(js.undefined, Some(e))
    promise.applyDynamic("then")(ok, not): Unit

  private[node] def await[T](p: js.Promise[T]): T =
    LinkingInfo.linkTimeIf[T](LinkingInfo.isWebAssembly) {
      Waits.run(() => js.await(p)) // inside the web stack's interceptors (1.1, WP5, P4-F1)
    } {
      throw new IllegalStateException("the ORM on Node.js needs the WebAssembly backend with JSPI (docs/ARCHITECTURE.md 10.1)")
    }

  private def failure(e: js.JavaScriptException): Throwable =
    val d = e.exception.asInstanceOf[js.Dynamic]
    val code = d.selectDynamic("code")
    if js.typeOf(code) == "string" && code.asInstanceOf[String].length == 5 then
      val constraint = d.selectDynamic("constraint")
      new SqlFailure(code.asInstanceOf[String],
        if js.typeOf(constraint) == "string" then Some(constraint.asInstanceOf[String]) else None,
        d.selectDynamic("message").toString, e)
    else new SqlFailure("08006", None, s"node-postgres: ${d.selectDynamic("message")}", e) // the connection, not SQL
