# E-O9: Scala.js on WebAssembly, and pipelining in node-postgres

Read on 3 December 2026. Notes in my own words; nothing here was run.

## Scala.js

Sources: the release announcements of Scala.js 1.19.0
(<https://www.scala-js.org/news/2025/04/21/announcing-scalajs-1.19.0/>) and 1.22.0, and the WebAssembly backend page
of the Scala.js documentation.

* Since 1.22.0 the WebAssembly backend is declared stable. 1.22.0 also adds support for sbt 2.
* It needs a JavaScript host with ECMAScript 2022, a Wasm 3.0 engine, and `ModuleKind.ESModule`.
* `js.async { … }` and `js.await(…)` exist since 1.19.0. On WebAssembly they need the JavaScript Promise Integration
  (JSPI), which is standardised but not part of Wasm 3.0, so it is switched on explicitly:
  `.withWasmFeatures(_.withUseJSPI(true))`. Supported on Node.js from version 25.
* On WebAssembly only, `import scala.scalajs.js.wasm.JSPI.allowOrphanJSAwait` permits `js.await` anywhere, not just
  lexically inside `js.async`. It is checked at run time: a `js.async` block must enclose the call dynamically, and no
  JavaScript frame may lie between that block and the `js.await`.
* Limits of the backend: no `@JSExport`, a single module, and code that crosses into JavaScript often may be slower
  than on the JavaScript backend.

Consequence for the design (architecture 10.1): a mapper that awaits the driver's promise in one place can offer the
same direct-style API on Node.js as on the JVM. Whether orphan awaits behave as described under Node.js 26 with
node-postgres is assumption A-O3.

## node-postgres

Source: the "Pipelining" page of the node-postgres documentation (<https://node-postgres.com/features/pipelining>).

* Pipelining is opt-in: `new Client({ pipeline: true })`, or the same option on a pool. Queries issued without
  awaiting each other are then sent without waiting for earlier results.
* Each pipelined query has its own error boundary, because the driver sends a `Sync` message after each query. A
  failing query does not affect the others.
* The page advises against pipelining inside a transaction when a later query depends on an earlier result.

Consequence for the design (5.5): several statements sent this way are **not** one implicit transaction. Atomicity
needs `BEGIN` and `COMMIT` around them. pgJDBC behaves differently: a multi-statement `execute` is sent with one
`Sync`, and a failing fifth statement undid the first (E-O5 detail). One statement is atomic on both.
