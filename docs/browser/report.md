# The ORM in the browser (14.5; draft 0.25)

The owner decided on 2026-12-08 (Q-O17): a Web Worker on sqlite-wasm's synchronous API, OPFS through `opfs-sahpool`,
one tab, the current four browsers, plain JavaScript first, no synchronisation. Schema changes go through the ORM DDL
manager (14.6).

## Module

| Module | Platform | What |
|---|---|---|
| `scala-ee-orm-sqlite-browser` | Scala.js | `BrowserSqlite.open`, `BrowserSqlite.memory`, `BrowserSqliteSource`, `OpenInAnotherTab` |

It needs the npm package `@sqlite.org/sqlite-wasm` (3.54.1-build1, in this project's `node_modules` only), imported by
its name. A bundler resolves it; without one, the page's build maps the name to the package's browser build (a worker
has no import map; `conformanceBrowserBundle` shows the rewrite).

```scala
// in a module worker
BrowserSqlite.open("app.db").`then`[Unit] { source =>
  val db = new Database(source, dialect = Sqlite.dialect)
  new DdlManager(db, Sqlite.ddl).migrate(Reflection.of[Note])
  db.session { … }   // synchronous from here on
}
```

## How it works

* **Opening** is asynchronous, the one asynchronous step:
  1. the Web Lock `scala-ee-orm:<directory>`, requested with `ifAvailable` (or waiting, `waitForLock = true`)
  2. the WebAssembly module
  3. the VFS `opfs-sahpool` in `directory` (default `.scala-ee-orm`)
  4. the file
* **The lock's unit is the directory.** The VFS holds a synchronous access handle on every file of its directory, so a
  second tab could not open even another file there. The lock is held by a promise that never settles while the
  worker lives. If the opening fails, the lock is let go.
* **The connection.** `BrowserSqliteSource` is one `oo1.DB`, set up like the other SQLite sources:
  * `foreign_keys` and `case_sensitive_like` on, transactions `BEGIN IMMEDIATE`
  * parameters bound up to the text's highest `?n`
  * `Sqlite.RowsAsJson` answered as object rows
  * failures named by SQLite's extended result code (`SQLITE_CONSTRAINT_FOREIGNKEY`, …), so the dialect classifies them
    as on the JVM
* **One connection.** A worker is single-threaded, so a lease during a transaction joins it.
* **Without OPFS:** `BrowserSqlite.memory()` is a database in memory, for tests, Node.js and browsers without OPFS's
  synchronous handles.

## Verification

**The program.** `conformance-browser` runs G2's slice, then the DDL manager on the same database: it adopts the
tables as revision 1, and a second run finds no change.
* In a browser it runs in a module worker on OPFS, `orm_conf.db`, created anew.
* On Node.js it runs in memory.

**The page.** `conformance-browser/web/index.html` compares the lines with `conformance/golden-sqlite.txt` and asks
for the DDL line.

| Run | Result |
|---|---|
| `conformanceCheck`, row `node-wasm-sqlite` (Node.js 26, in memory) | 19 lines equal to the golden file; all 8 runs PASS |
| Chromium 153, OPFS | PASS, 20 lines (19 + DDL), about 350 ms |
| Chromium 153, a second tab of the same profile | refused at once: `OpenInAnotherTab` |
| Chromium 153, the second tab again after the first closed | PASS: the lock was free, the file opened anew |
| Firefox 161 (the installed one, Playwright's BiDi channel), the same three steps | PASS, refused, PASS |
| WebKit 26.6 (Playwright's Windows build), OPFS | fails: `createSyncAccessHandle` is "not supported" by its backend, and an ephemeral context refuses OPFS altogether |
| WebKit 26.6, in memory (`?memory`) | PASS: the ORM runs on JavaScriptCore |

**Not checked here.** Safari on macOS and iOS supports the synchronous handles from version 17 on; it needs a Mac, and
there is none here. Edge is Chromium.

**Finding F-B1 (Reflection): fixed in Reflection 1.0.1 (510ca35); this build moved to 1.0.1 with the family on
2026-12-08.** In a module with Reflection 1.0.0's sbt plugin, a call of `js.Promise#then` broke the plugin's TASTy
reading: "undefined: opened.then" (R111). `then` is overloaded. The sample program used `toFuture` instead until the
move; since then it calls `then` (`BrowserMain`), and `conformanceCheck`'s row `node-wasm-sqlite` and the page in
Chromium and Firefox pass with it. Applications on Reflection 1.0.0 that call `then` in such a module still meet it.

## Running it

```powershell
sbt --server "conformanceBrowserBundle"
node conformance-browser/web/serve.mjs . 8737
# then open http://127.0.0.1:8737/conformance-browser/web/index.html (or with ?memory)
```

The static server serves the repository's root, `.mjs` as JavaScript and `.wasm` as `application/wasm`; no
`COOP`/`COEP` headers are needed.

## Not yet

* WebAssembly output (point 5, later)
* a page–worker message protocol as a library: the application writes its own
* Safari on a Mac
