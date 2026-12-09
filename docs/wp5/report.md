# WP5: open G2 items (P4-F1, P4-F6)

Done 2026-12-09, draft 0.61, except what needs the owner's hardware (D6).

| Item | Built |
|---|---|
| **P4-F1**: suspension through the web stack | The `wasm` row of `conformanceCheck` now also serves two requests on Servlet's container under `ServerOptions.DirectStyle` (Node.js linked to WebAssembly with JSPI): the ORM's `OrmFilter` opens a unit of work per request, the servlet reaches its session through CDI's request-scoped `CurrentSession` (CDI's test kit with `OrmExtension`, the database as a `@Singleton` producer), and every statement suspends the request's turn on node-postgres (`conformance-wasm/…/WebStack.scala`). The line `wasm: two interleaved requests …` must say: equal results, read-only sessions of their units, the same session after every suspension, the second request started before the first ended, every request suspended; `conformanceCheck` fails otherwise |
| the finding behind it | The first run failed: a request resumed after a wait for the database without its request context (`ContextNotActiveException`, the other request's session). The ORM's waits are orphan `js.await`s of its own, which Servlet's `Suspension` did not see, so CDI's way-2 interceptor (Servlet 7.4) never unbound and rebound the contexts. Fixed by a seam in the core, `spi.Waits` with `WaitInterceptor` (every `NodePgSource` wait runs inside it), and `OrmFilter.suspension`, which every `OrmFilter` registers: a wait for the database is one of Servlet's suspensions. An integration without the filter registers it with `Waits.add` |
| **P4-F6**: one leased connection per transaction | The `leases` line of G2, on every runtime and both dialects: a transaction of three statements on one lease, open inside, released after; a failed transaction on one lease, released after (`CountingSource` in the conformance program) |
| Safari, a network hop (D6) | Not done: they need the owner's Mac or iPhone and a second machine |

Tests: `conformanceCheck` (the `leases` line in `golden.txt` and `golden-sqlite.txt`, the `wasm` row's web line),
`Wp5Suite` (the order of `Waits`' interceptors; the filter's registration reaching Servlet's interceptors).