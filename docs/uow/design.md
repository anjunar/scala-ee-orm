# Unit of work and transactions (1.1)

**Status:** a proposal **[P]**, 2026-12-08. The owner decided on Q-AS1 (anjunar-stack plan, 14:20 local): transactions
live in the ORM, and there is no member "Scala EE Transaction". This document is the one design that three items of
that plan share:

* **A-O3**: the ORM's transactions and the request's unit of work
* **A-RS2**: the unit of work in JAX-RS
* **A-C2**: CDI's transactional observers

The ORM builds what this document assigns to it. JAX-RS and CDI build their parts from it in their own repositories,
and each records the request in its own documents.

Sources:
* the ORM's code as built (`Session.transaction`, `OrmFilter`, `CurrentSession`, `@Transactional`; architecture 4.5,
  8.3, 8.4)
* the stack's `TransactionFilter` and `TenantTransaction` (`anjunar-stack/platform/jvm/…`)
* audit findings F-AS3, F-AS4 and F-AS15
* JAX-RS 12.7 (XR-RS6)
* CDI 8.4 (ADR-C10, `Observes.during`)

## 1. What the stack needs, and what the ORM has

| Need (the stack today) | Count | The ORM 1.0 | Here |
|---|---|---|---|
| One transaction per request; reads roll back; writes commit after the body is written (`TransactionFilter`) | every request | `OrmFilter(transactional = true)` around the synchronous chain; no read-only mode; tenant and locale not set (F-AS3) | 4, 5 |
| `@Transactional(REQUIRES_NEW)` | 11 | `@Transactional` without attributes; a nested call joins | 2.2, 6 |
| `afterCompletion` hooks | 5 | after-commit only for saves (`SaveObserver`, CDI `Saved`) | 2.4 |
| A time-out on workers' transactions (`TenantTransaction`) | 13 | none | 2.3 |
| Work outside a request in a tenant (`TenantWorker`) | 13 | `db.sessionIn(SessionScope(…))` | 3 |
| Isolation level | (Hibernate's default) | `begin()` takes nothing | 2.3 |
| `retrying` around a transaction | | retries only outside a transaction | 2.5 |

One difference shapes everything below. JPA writes at flush, so the stack's filter flushes before the body and
commits after it. **The ORM writes at `save`**, one statement per save (5): when the resource method returns, every
statement of the request has run. Only `COMMIT` is left, and nothing that serialising the body does can add a write.
So the ORM can commit **before** the body is written, and a failed commit can still become an error response. Lazy
loads while the body is written read through the still-open session, outside the transaction.

## 2. The ORM's API (A-O3)

### 2.1 Options

```scala
enum Propagation:
  case Required     // join a running transaction, or begin one (today's behaviour)
  case RequiresNew  // always a new transaction, in a new session (2.2)
  case Mandatory    // join; without a running transaction an IllegalStateException

enum Isolation:
  case ReadCommitted, RepeatableRead, Serializable

final case class TransactionOptions(
    propagation: Propagation = Propagation.Required,
    readOnly: Boolean = false,
    timeout: Option[FiniteDuration] = None,
    isolation: Option[Isolation] = None      // None: the database's default
)

session.transaction(body)                                  // as in 1.0: Required, read-write
session.transactionWith(TransactionOptions(readOnly = true, isolation = Some(Isolation.RepeatableRead)))(body)
session.transactionWith(TransactionOptions(propagation = Propagation.RequiresNew)) { s ?=> … }
```

**The name `transactionWith`** (decided during WP10, by recommendation): an overload `transaction(options)(body)` beside
1.0's `transaction(body: => A)` is a trap. A body of type `Nothing` (one that ends in `throw`, or `???`) conforms to
`TransactionOptions`, so Scala picks the overload with options, evaluates the body as its argument, outside any
transaction, and drops the rest. WP10's first test run met exactly this. A name of its own has no such case.

**Joining** (`Required` or `Mandatory` inside a transaction) checks the options against the running transaction:
* A read-write call inside a read-only transaction is an `IllegalStateException`, before any statement.
* A shorter timeout tightens the deadline.
* A different isolation level is an `IllegalStateException`, because it can no longer be changed once statements have
  run.

### 2.2 `RequiresNew`

A new transaction needs its own connection. Its rows must also not mix with the outer transaction's in one identity
map: the outer one may roll back what the inner one already sees. So **`RequiresNew` runs its body in a new `Session`**
of the same database and scope, handed to the body as a context parameter:

```scala
def transaction[A](options: TransactionOptions)(body: Session ?=> A): A
```

* With `Required` the parameter is the session itself, so `body` can ignore it.
* With `RequiresNew` it is the new session. It is closed after the commit or rollback.
* What the new session loaded is its own: the outer session sees it only by loading again. This is what JPA does: a
  new transaction has a new persistence context.
* The outer transaction keeps its connection meanwhile, so a source needs two free connections. On SQLite see 7.

### 2.3 Read-only, time-out, isolation

| Option | PostgreSQL | SQLite |
|---|---|---|
| `readOnly` | `begin; set transaction read only`; the session is read-only too (`save` refuses, no snapshots, 4.2) | `begin deferred` instead of `immediate` (7) and `pragma query_only = on` for the transaction |
| `timeout` | `set local transaction_timeout = '<ms>'` from PostgreSQL 17 on; on 15 and 16 `statement_timeout` and `idle_in_transaction_session_timeout` for the transaction, unless the application's own are stricter (1.2); and the ORM's own deadline | the ORM's deadline; `busy_timeout` capped to what remains |
| `isolation` | `set transaction isolation level …` | always serialisable: `ReadCommitted` and `RepeatableRead` are met by it and accepted |

**The ORM's deadline.** `TransactionTimedOut` (a new `OrmException`) is thrown and the transaction rolled back:
* before a statement, when the deadline has passed
* at commit, when it has passed

It holds on every runtime, also where the database cannot interrupt the transaction itself.

**SPI.** The statements after `BEGIN` come from the dialect: `Dialect.begin(options): Vector[String]`. It is a new
concrete member with an empty default, so dialects of 1.0 keep working (14.4, `apiCheck`). Since 1.2 the session calls
`begin(options, server)`, whose second parameter is the server's major version, by name: only a time-out reads it. The begin itself stays
`DbConnection.begin()`. A source that must begin differently for a read-only transaction overrides a new concrete
`DbConnection.beginReadOnly(): Unit = begin()`; SQLite's sources do.

### 2.4 Hooks

```scala
session.beforeCommit(f: => Unit)               // after the body, before COMMIT; a failure rolls back
session.afterCommit(f: => Unit)                // after COMMIT
session.afterRollback(f: => Unit)              // after ROLLBACK (also a timeout, a failed commit)
session.afterCompletion(f: Outcome => Unit)    // either; Outcome: Committed, RolledBack, Unknown
```

* **Inside a transaction:** a hook belongs to the outermost transaction of that session. Hooks run in registration
  order. After commit, `SaveObserver`s run first, as today (8.4), then the hooks.
* **Outside a transaction:** registering a hook is an `IllegalStateException`. The caller says what it means; CDI's
  rule is in 6.3.
* **Failures:**
  * A failing `beforeCommit` rolls back, and the failure reaches the caller.
  * A failing after-hook does not undo the outcome: its exception reaches the caller of `transaction` after the other
    hooks have run, the further ones added as suppressed.
* **A commit lost in flight** (`CommitUnknown`) runs the `afterCompletion` hooks with `Unknown`, and neither
  `afterCommit` nor `afterRollback`.

### 2.5 `retrying`

`retrying(n) { transaction { … } }` retries the whole transaction on `StaleAggregate`; this works today and is
documented. Inside a running transaction `retrying` does not retry: the transaction is rollback-only after the failure
(4.5). In 1.1 that case is an `IllegalStateException` at the call, instead of a silent single attempt.

## 3. Scopes: tenant, locale, read-only

Every session the integrations open gets a `SessionScope` (8.1, 8.2). That covers F-AS3: today `OrmFilter` and
`CurrentSession` call `openSession()` without one. The application supplies the scope through one SPI:

```scala
trait SessionScopes:
  /** The tenant and locale of the current request or job; asked once per unit of work. */
  def current: SessionScope
```

* The servlet filter and the REST stage take a `ServletRequest => SessionScope` as well, for applications without CDI.
* Under CDI the application declares a `SessionScopes` bean, usually request-scoped, over its tenant resolution and
  `Accept-Language`.
* Work outside a request keeps `db.sessionIn(SessionScope(tenant = …)) { … }` with
  `transactionWith(TransactionOptions(timeout = …))`. This replaces `TenantTransaction`.

## 4. The unit of work of a request

One object in the ORM's core is shared by every integration, so that the servlet filter, the REST stages and CDI
behave alike:

```scala
final class UnitOfWork(db: Database, scope: SessionScope, mode: WorkMode):
  def session: Session                // opened at once; read-only for WorkMode.Read
  def beforeBody(failed: Boolean): Unit // the method returned (or failed): commit or roll back a write
  def end(): Unit                     // after the body: end a read transaction, close the session

enum WorkMode:
  case Read                                  // read-only session, no transaction
  case ConsistentRead(isolation: Isolation)  // read-only transaction until the body is written
  case Write(options: TransactionOptions)    // transaction until before the body
```

| Mode | Begin | After the method, before the body | After the body |
|---|---|---|---|
| `Read` (GET, HEAD) | read-only session | nothing | close |
| `ConsistentRead` | read-only transaction (`RepeatableRead`) | nothing | roll back, close |
| `Write` (POST, PUT, PATCH, DELETE) | session, transaction | commit when the method returned and the status is below 400, else roll back | close |

* **A failed commit before the body** becomes the response:
  * `CommitUnknown` is a 500.
  * Other failures go through the exception mappers as any exception of the method.

  This needs the REST stage of 5, because a servlet filter cannot see the response's status before the body.
* **Lazy loads while the body is written** run through the open session:
  * in `Read` mode, each as its own statement, as all reads of a read-only session
  * in `Write` mode, after the commit, outside the transaction, with the guarantees of 4.2
* **The mode of a request.** By HTTP method by default. An annotation of the resource method overrides it:
  * `@Transactional` makes a GET a write. The stack's OAuth callbacks need this (`writesOnRead` today).
  * `@ReadOnly` makes a POST a read (`readsOnPost` today).
  * `@ConsistentRead` gives a GET a transaction.
* **One unit per request.** A dispatch inside the request (forward, include) finds the one that is there, as
  `OrmFilter` does today.

## 5. JAX-RS (A-RS2)

The ORM ships the REST unit of work as a provider in a new module, **`scala-ee-orm-rs`**, beside its servlet and CDI
modules. It is built on stages JAX-RS provides. JAX-RS builds the stages; the ORM builds the provider.

**What JAX-RS adds (A-RS2):**

1. **A stage after the resource method and the response filters, before the body is written**, with:
   * the status, and whether an entity follows
   * a way to replace the response with an error. Today a response over 8 KiB is committed before code after
     `proceed()` runs (F-AS3).
2. **A stage after the body is written**, also when writing failed. The writer interceptor's `aroundWriteTo` is that
   stage today. A response without an entity (204, HEAD) must reach it too, or a separate end stage must exist.
3. **The resource method in the request stage**, so that the request filter can choose the mode (`ResourceInfo`
   exists; it must be available before the method runs).
4. **An unmapped exception runs the response filters and writer interceptors**, as a mapped one does, so that a unit of
   work always ends.
5. **On Node.js these stages may wait** (JAX-RS 8.2). The ORM needs no waiting form: its session is direct style on
   every runtime (Q-O5), so the provider is synchronous.

**The provider:**
* The request filter asks `SessionScopes` and opens the `UnitOfWork`. A unit that a servlet filter or CDI already
  opened is used instead.
* Stage 1 calls `beforeBody`; stage 2 calls `end`.
* With CDI, the unit's session is what `CurrentSession.get` answers during the request.

An `EntityLoader` for path parameters (XR-RS6, first row) goes in the same module and uses the request's session. It
is not part of this design's gate.
**As built** (`docs/orm-rs/report.md`, draft 0.35): `OrmUnitOfWork` in `scala-ee-orm-rs`, registered as an instance
with priority 500; the mode's annotations are the CDI module's `@Transactional` and `@ReadOnly` with its options, and
`@ConsistentRead` of `orm-rs`; `OrmSessionBinder` gives a resource method its `Session`. Since JAX-RS 1.1 fixed F-ORS-1 (draft 0.39), a request's properties are the servlet request's attributes behind the
REST servlet: the provider joins a unit the servlet filter opened, and only the opener commits and ends it; a method
that asks for more than the open unit gives is refused (`OrmRest.refusal`), never downgraded.


## 6. CDI (A-C2)

### 6.1 `CurrentSession`

* It opens the session with `SessionScopes.current`, read-only when the request's unit is.
* If a `scala-ee-orm-rs` or servlet unit of work runs, it answers that unit's session instead of opening its own.
**As built** (`docs/wp10/report.md`, draft 0.36): the unit is found through `Database.onUnitOfWork`, a listener the
CDI extension registers on the application's `Database` bean; it attaches each unit to the request context active when
the unit opens, so neither the servlet attributes nor the REST properties are needed. Without a unit, `get` keeps 1.0's
own session, now in `SessionScopes.current`; a second unit in one request is refused.


### 6.2 `@Transactional` with options

`Transactional` is an annotation of 1.0 without members; adding members would break its uses (`apiCheck`). Options are
therefore separate interceptor bindings, read by the same interceptor:

```scala
@Transactional                      // Required, read-write (1.0)
@Transactional @RequiresNew         // the 11 uses of the stack
@Transactional @ReadOnly
@Transactional @TransactionTimeout(seconds = 30)
@Transactional @IsolationLevel(Isolation.Serializable)
```

* **`@RequiresNew` and the request session.** The intercepted method runs in the new session (2.2), but a bean cannot
  receive it as a parameter. So the interceptor makes it `CurrentSession.get`'s answer for the duration of the call,
  then restores the outer one.
* **Self-invocation** is intercepted on subclassed beans (CDI Q-C15), so `this.m()` with `@RequiresNew` works as in the
  stack.

Decision Q-UOW1 (section 9) offers the alternative of members on a new annotation.

### 6.3 Transactional observers

* **CDI keeps the SPI.** It defines a `TransactionServices` SPI in its API (CDI 8.4, ADR-C10), for example:

  ```scala
  trait TransactionServices:
    def isActive: Boolean
    def register(phase: TransactionPhase, notify: () => Unit): Unit
  ```

  The observer notifier calls it for an observer whose `during` is not `InProgress`. Without a registered
  `TransactionServices`, or without an active transaction, the specification's rule applies: notify at once (S §9.4.5).
* **The ORM implements it.** `scala-ee-orm-cdi` implements the SPI over `CurrentSession`:

  | `TransactionPhase` | Session hook |
  |---|---|
  | `BeforeCompletion` | `beforeCommit` |
  | `AfterSuccess` | `afterCommit` |
  | `AfterFailure` | `afterRollback` |
  | `AfterCompletion` | `afterCompletion` |

  `isActive` is `CurrentSession.isOpen && get.inTransaction`, with no session opened only to ask.
* **No veto through an observer.** As the specification says, a `BeforeCompletion` observer cannot veto the commit: the
  ORM calls it from `beforeCommit` for notification only, and an application that must refuse a commit registers
  `session.beforeCommit` itself, which is the veto point. Agreed with the CDI session on
  2026-12-08: `@Transactional`, `@RequiresNew`, `@ReadOnly`, `@TransactionTimeout` and `@IsolationLevel` are the ORM's
  bindings, read by the ORM's interceptor (`scala-ee-orm-cdi`, 6.2); CDI delivers only this SPI, `@Observes(during)`,
  the deferred notification, `ObserverMethodConfigurator.transactionPhase` and its diagnostics C133 and C209. The
  CDI-dependent parts of WP10 are built after CDI's `1.1.0-SNAPSHOT` with the SPI is published.
* **The `Saved` event** stays as it is: fired after the statement, or inside a transaction after its commit. With the
  SPI an application can observe it with `during = AfterSuccess` instead, which means the same.

## 7. SQLite: one writer

SQLite has one write lock per database file. The ORM's SQLite sources begin every transaction `IMMEDIATE`: the lock is
taken at `BEGIN`, so a transaction fails or waits there rather than halfway.

| Case | Rule |
|---|---|
| Read-only transaction | `BEGIN DEFERRED` (`beginReadOnly`): no write lock; in WAL mode a snapshot that writers do not block |
| Write transaction | `BEGIN IMMEDIATE`, waits up to `busy_timeout` (5 s by default; capped by `timeout`), then `SQLITE_BUSY` as `DatabaseError` |
| `RequiresNew` inside a **write** transaction | **refused** with an `IllegalStateException` before the inner `BEGIN`: the inner transaction would wait for the outer one's lock until its timeout. A read-only `RequiresNew` is allowed where the source has a second connection |
| `RequiresNew` in the browser (one connection per worker) | refused inside any transaction |
| Two requests that write at once (JVM, Node.js) | serialised by the lock; the second waits up to `busy_timeout`. A pool of more than one connection gains nothing for writes, so the JVM source keeps several connections for reads only |
| `Read` requests | a read-only session without a transaction, so readers never take the write lock |

## 8. Asynchronous requests, Node.js

* **A session belongs to one request.** It may be used from the request's continuations (an `AsyncResponse` resumed
  later, a `Future`'s callback) but never from two threads at once. On the JVM the executor's hand-over gives the
  ordering; on Node.js there is one thread.
* **A write transaction does not span a suspension.** In `Write` mode, `beforeBody` runs when the method's result is
  there, so in an asynchronous method it runs after the resume. A transaction that is open while the request waits
  holds a pooled connection: allowed, but its `timeout` applies. A method that suspends without one gets the default
  30 s (`Database(transactionTimeout = …)`).
* **The servlet filter.** `OrmFilter` keeps its rule that a transaction covers only the synchronous part of the chain.
  The REST unit of work is the one to use for asynchronous resources.
* **Node.js.** Through JSPI the session's statements suspend the WebAssembly stack while the driver waits (Q-O5). Other
  requests run meanwhile, each with its own session and, in a transaction, its own pinned connection of the
  node-postgres pool.

## 9. Decisions for the owner

**[D]** All four as recommended, by the owner's delegation of 2026-12-08, 14:44 ("Kläre so viel wie möglich selbst … nur wenn
es wirklich harte Entscheidungen sind bitte fragen").

| # | Question | Recommendation |
|---|---|---|
| Q-UOW1 | How `@Transactional` gets options | **Separate bindings** (`@RequiresNew`, `@ReadOnly`, `@TransactionTimeout`, `@IsolationLevel`) beside the unchanged `@Transactional`: compatible with 1.0, one interceptor. The alternative is a new annotation with members (`@Tx(propagation = …, readOnly = …)`), which is more compact but a second way to say the same |
| Q-UOW2 | When a write request commits | **Before the body**, after the method and the response filters (4): a failed commit can still become an error response, and lazy loads while writing need no transaction. The stack commits after the body today because JPA flushes late; the ORM has nothing left to flush |
| Q-UOW3 | Default mode of GET | **`Read`**: a read-only session, no transaction. Each load is one atomic statement (5), so a GET sees each aggregate consistent, though not all of them at one instant. `@ConsistentRead` where a page needs that |
| Q-UOW4 | Where the REST provider lives | **In the ORM's repository** (`scala-ee-orm-rs`), as the servlet and CDI modules do. JAX-RS builds only the stages. The alternative is the provider in JAX-RS's CDI module, which would give JAX-RS a dependency on the ORM |

## 10. Work and gates

| Who | What | Size | Gate |
|---|---|---|---|
| ORM | 2 (options, `RequiresNew`, hooks, deadline, dialect `begin`, `beginReadOnly`), 3 (`SessionScopes`), 4 (`UnitOfWork`), `OrmFilter` with scope and mode, 6.1, 6.2, 6.3's implementation, 7 | 4 | Tests on PostgreSQL and SQLite: each option, `RequiresNew` with its own session and a rollback of the outer, each hook with each outcome, timeout on both, SQLite's refusals; the servlet filter with a scope; `apiCheck` |
| ORM | `scala-ee-orm-rs` (5), after JAX-RS's stages | 1 | A REST program on JVM and Node.js: GET read-only, POST commits before a 100 KB body, a failing commit answers 500 with filters run, `@Transactional` GET writes |
| JAX-RS | A-RS2: the stages of 5 (1 to 4) | 3 | its own conformance, then the ORM's REST program |
| CDI | A-C2: `TransactionServices` and the notifier's deferral (6.3) | 2 | its own tests with a fake `TransactionServices`, then the ORM's CDI suite with each phase |

**Order.**
1. The ORM's core first (2 to 4). It needs nobody.
2. CDI's SPI, and the ORM's implementation of it.
3. JAX-RS's stages, then `scala-ee-orm-rs`.

Each repository records the request it receives (F-AS1): CDI and JAX-RS from this document, the ORM in its
architecture (8.3, 8.4) when it builds.
