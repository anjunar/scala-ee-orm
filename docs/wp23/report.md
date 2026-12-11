# WP23: conditions, orders and paths from selectors

Draft 0.72, 2026-12-11. Asked by the Anjunar stack's move (`ANJUNAR-STACK-PLAN.md`, section D.paths) on the owner's
words of 2026-12-11, after WP22: "Da fehlt noch etwas in dem SQL. Wir können doch die Properties aus einen Makro
ableiten und müssen nicht Strings übergeben". His example was the member directory, which named a profile setting by
a string beside the member it governs (`sees(account, "nickName", viewer)`); the stack's search providers named every
member they filter or sort by as a string (`Paths.named`, the stack's own `OrmSorts.member("status")`, 30 conditions,
38 default orders, 38 lists of sortable members).

A query's lambdas already name members through Property's capture protocol (7.1). What was missing were the forms for
code that builds a condition or an order before the query exists, as a search provider does: it returned names.

## What is new

| Form | What it is | Compiled as |
|---|---|---|
| `Pred.of[T](t => …)` | a condition written as a `where` lambda, outside a query; one clause with a scope of its own | the lambda's `rooted1`, as `where` |
| `Sort.of[T](t => …)` | an order key written as an `orderBy` lambda | as `orderBy` |
| `Sort.all[T](t => Seq(…))` | several order keys of one lambda, a search's default order | each key as `orderBy` |
| `Paths.of[T](_.member)` | a member's path at the query's root, typed by the member: `Paths.of[Post](_.publishedAt)` is an `Expr[Option[LocalDateTime]]` | as a named path (`Paths.scope`), so several sit in one clause |
| `Paths.at(path)` | a `PropertyPath` at the query's root, for selectors written with `PropertyPath.all` | as a named path |
| `translations.get(_.title, "en")`, `set`, `remove`, `texts` | the translation editor (WP2) names a localized member by a selector, typed by it: `get` answers the member's type, for an `Option` member its element | the member's name, as before |

`Paths.of[T]` returns `Paths.Of[T]`, whose `apply` takes the selector, so that the member's type is inferred while
the root is given. The selector goes through the capture protocol (`rooted1` around `PathCapture.path`), so a misspelt
member, a value of another type or a member of another root does not compile; the path it captures is the selector
form's (`PropertyPath[T](_.member)`), and `Paths.at` takes it to the root's scope.

`session.translations(entity)` answers a `Translations[E]` of the entity's class, so that its selectors are typed; the
forms by name stay beside them. `Paths.named` stays, for a name that arrives at run time from outside the program; the stack's request parameter
`sort=-created` is resolved against the selectors' names (`PropertyPath.all`, the members' names joined by dots), not
passed on.

## Compatibility

`Sort` has an explicit companion now. Its `toString` is the one the compiler wrote for 1.0's synthetic companion,
which TASTy-MiMa holds 1.1 to (`sbt apiCheck` PASS against the `1.0.x` baseline).

## Tests

`Wp23Suite` (on PostgreSQL and SQLite): a `Pred.of` added with `withPred` beside a query's lambda, two of them as two
clauses, `Sort.of` and `Sort.all`, `Paths.of` typed (`Expr[Int]`, `Expr[String]`), two `Paths.of` in one clause and
one beside a lambda's path, the paths of `PropertyPath.all` by their names, the selector's path equal to the captured
one, `deleteMatching` with a `Pred.of`; the translation editor by selectors (an optional member's element, a removal,
the texts, a save read back in another locale); and that a misspelt member or a value of another type does not
compile (`compileErrors`), for the editor too.

## The stack

`OrmSorts` (stack `platform/jvm`) takes the sortable members as selectors (`OrmSorts.members[Ticket](_.created,
_.status, _.id)`) and the default order as `Sort.all`; `SearchField[TicketSearch](_.status)` names a search's field
by Property's selector macro and reads it through the selector instead of Java reflection; the blog's localization
reads and writes a post's languages with `translations.get(_.title, locale)`; the member directory's
`sees(account, account.nickName.col, viewer)` takes the setting from the member the path ends at. The stack's
`importCheck` refuses `Paths.named`, `PropertyPath.fromSteps` and a `PathStep.Member` of a literal in its main sources.
