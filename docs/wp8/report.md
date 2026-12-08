# WP8 of 1.1: validation paths (Q-P54, Validation's Q-V21 and A-V4; draft 0.38)

On Scala EE Validation 1.1.0-SNAPSHOT (master afa06ba, draft 0.21): `Violation.propertyPath`, a Scala EE Property
`PropertyPath` (outside `equals`), `Violations.at(path)` for every index and key, steps by the member's own name, `each`
for an element.

## What it adds

| Item | API |
|---|---|
| Pass-through | `OrmValidation` needs no change: a save's `ConstraintViolationException` carries Validation's violations, each with its canonical path (`PropertyPath[VTeam](_.members.each.nick)` for `members[1].nick`) |
| Unique keys | `UniqueKeys(constraint -> path, …)` in `scala-ee-orm-validation`: `violation(failure, root)`, `violations(failure, root)` and `saving(root)(body)` turn a `UniqueViolation` of a named key into a `Violation` with the same `path`, `propertyPath` and `rootClass` Validation gives the member, constraint `UniqueKey(constraint)`, message "is taken already", the member's value as the invalid value. `saving` throws Validation's `ConstraintViolationException`, with the `UniqueViolation` suppressed in it |
| Refused | a key whose path passes a collection (`each`): the database's failure names no element; a key of another root or one not named stays a `UniqueViolation` |

## Decided on the way (by recommendation)

* **The application names its keys until WP13.** The ORM declares no unique constraint of a member yet; WP13's
  `@Unique` will fill `UniqueKeys` from the schema. The mapping by constraint name works for keys created by DDL
  today.
* **Root-level and embedded members only.** A unique key over an owned collection's element (a composite key with the
  parent's column) would need the failing row's values from the database's detail; that waits for WP13's composite
  keys.
* **`StaleAggregate` and `AggregateDamaged` keep their entity and id.** They name an aggregate, not a member, and the
  plan asks no path of them; queries already capture members by Property's paths (the same macro), so a violation's
  path and a query's selector are one value (`Wp8Suite`'s last case).

## Verification

`Wp8Suite` (4 cases, the laboratory, a unique key `v_team_name_key` added by DDL):

| Case | Shows |
|---|---|
| Validation's paths | a blank name and a blank nick of the second member: `Violations.at(PropertyPath[VTeam](_.name))` and `…(_.members.each.nick)` find them, the latter at `members[1].nick` |
| the database's | a duplicate name: the `UniqueKey` violation's `propertyPath`, `path` and `rootClass` equal Validation's for the blank name; `Violations.at` over both sources finds two |
| refused | another key name and another root stay `UniqueViolation`; a path through `each` is an `IllegalArgumentException` |
| queries | a query on the member finds the row; the selector's path equals the violation's |

Full regression: `pocTests/testFull` 31 suites, 153 cases (162 passed lines with the pilots' 6 and 3), `pilotUser/testFull` and `pilotGallery/testFull` green, `apiCheck` PASS (fixture: MiMa 3, TASTy-MiMa 3, as expected), `conformanceCheck` PASS.

Nothing found off in Validation 1.1.0-SNAPSHOT: `withPropertyPath`, `Violations.at` and `Engine.className` (the root's full name) were enough.
