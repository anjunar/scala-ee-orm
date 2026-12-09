# WP7 of 1.1: JSON references and owner pointers (XR-O4, XR-O6; draft 0.37)

The ORM's side of the JSON mapper's 1.1 (A-J1; `scala-ee-json-mapper` master, 1.1.0-SNAPSHOT,
`docs/v1.1/report.md` 4). The module `json-mapper` moves to the mapper's 1.1.0-SNAPSHOT.

## What it adds

| Item | API |
|---|---|
| References | `OrmJson.RefAdapter`, the mapper's `ReferenceAdapter[Ref[?]]`: `id`, `loaded` (never loads), `empty`, `of` (a loaded `Ref` to the resolver's root), `targetMember = "get"` |
| Owner pointers | `OrmJson.configure` marks `@Owner` with `builder.ownerPointer[Owner]`: never read from a document, not written by `View.all`, written as the owner's identity only where a view names it |
| `configure` | `identity[Entity](_.id)` as in 1.0, plus `reference(RefAdapter)` and `ownerPointer[Owner]` |
| The resolver | `SessionResolver` unchanged: a reference's identity comes in the same rounds as a root's, one statement per class and round, authorised by `ResolverPolicy.mayUse`; `Existing(root)` becomes `Ref.of(root)`, an unknown or refused identity `reference-refused` |
| `OrmJson.ref` | 1.0's codec reads the mapper's `{"id": …}` too, beside the id string |

## D-W1 as built

The plan's D-W1 keeps 1.0's wire form by default. As built: the form follows the codec, since a codec for the applied
type wins in the mapper (its 6.5).

* An application of 1.0 registers `OrmJson.ref()` per reference type (`codec[Ref[Customer]](OrmJson.ref())`); it keeps
  writing the id as a string, and the codec now also reads `{"id": …}`. Nothing changes for its clients.
* An application that leaves the codec out gets the mapper's form, `null` or `{"id": …}`, written without loading and
  read through the resolver. That is the switch; the plan's `OrmJson.references(objectForm = true)` is not needed and
  not built.
* **F-W7-1 (to the mapper), fixed there** (json-mapper master 74dd034, 1.1.0-SNAPSHOT): a bare string or number at a
  reference position reads as `{"id": …}`, decoded by the identity's own form, in a merge, a new object and a patch;
  `""` is `reference-not-found`. Writing and schemas are unchanged. So D-W1's promise holds: a server that drops the
  codec still accepts the string, and client and server move separately (`Wp7Suite`, "input").
* The mapper's 1.1 also refuses a view of an unrelated class where a form takes a `Type` (its C45). The ORM builds no
  such view: its main code builds no views at all, and its suites pass views of their own class.

## Decided on the way (by recommendation)

* **The adapter registers in `configure`**, not in a separate call: it changes nothing where a codec is registered,
  and an `@Owner` member must be marked in every mapper that sees one, or `View.all` would write the owner as a nested
  object.
* **The resolver loads the target** of a reference, as it does for a root: `ResolverPolicy.mayUse` needs the object to
  decide. A policy that accepts identities without loading (`Existing(Ref(id))`) can follow when one is needed.
* **The gate's first item** (the pilot's endpoints that set references move to plain documents) has nothing to move
  here: the pilots in `pilot/` use no JSON mapper; the stack's endpoints move with the stack (ANJUNAR-STACK-PLAN).

## Verification

`Wp7Suite` (7 cases, the laboratory; the documents of the mapper's scenarios `references` and `owner-pointers` with the
ORM's types):

| Case | Shows |
|---|---|
| write | `{"id": …}` without the codec, nothing loaded; a view through a loaded reference expands it, an unloaded one stays an identity; with `OrmJson.ref` the string of 1.0 |
| merge | the written document sent back asks the resolver nothing; another customer in one round and one statement, applied as a loaded `Ref`, saved as the foreign key; an unknown id and one the policy refuses are `reference-refused`; an unchanged one asks nothing |
| input | a key beside the identity: a `not-accepted` note, refused under strict rules; without the codec a bare string id reads as `{"id"}`, in a merge and in a patch, and `""` is `reference-not-found` (F-W7-1 fixed in the mapper); the codec reads `{"id"}` and the string |
| create | `prepareNew` with a reference: resolved in the round, saved |
| tracking | a reference loaded since is no change |
| owner pointers | not written by `View.all`, the owner's identity where named; another owner in a document is ignored (lenient) or refused (`read-only`, strict); the document sent back asks nothing |
| new child | a track a document adds gets its `@Owner` from Property's containment hook, not from the mapper, and is saved |

`Phase4JsonSuite` (1.0's codec use) unchanged and green.

| Run | Result |
|---|---|
| `pocTests/testFull` | 30 suites, 149 cases, all passed |
| `pilotUser/testFull`, `pilotGallery/testFull` | 6 and 3 passed |
| `apiCheck` | PASS (the module `json-mapper` against 1.0 too) |
| `conformanceCheck` | PASS |

## F-C4-5: `id` and `version` under every binding mode (2026-12-09)

The stack's port found it: under `BindingMode.Annotated` only annotated members are bound, and `Entity.id` and
`Root.version` carry no mapper annotation. A document then had no identity and no version, and references could not be
read ("no identity"). The stack bound both itself (`bind[Entity](_.name(_.id, "id"))`, `bind[Root](_.name(_.version,
"version"))`).

* `OrmJson.configure` and `configureClient` bind `id` and `version` themselves, under every binding mode. The client
  still reads the version and writes it back; only the version hook is the server's.
* An application's own binding stands: if the builder already names one of them otherwise (`memberNames`, read before
  the ORM binds), the ORM leaves it; a binding after `configure` is the later rule for the class and wins. Binding them
  under their own names once more, before or after, is no error, so the stack's binds can stay or go.
* `OrmJsonBindingSuite`: under `Annotated` and `All`, the server's mapper writes both, the client's reads both and a
  reference by its id and sends the version back; the stack's binds before and after `configure`; a renamed `id`/
  `version` of the application's wins, before and after.

**The stack's move:** drop the two `bind` calls (they are harmless if kept).

The mapper fixed it on its side too (json-mapper 5aece55, 2026-12-09): under `Annotated`, `identity`, `version` and
an owner pointer bind their members themselves. Checked together (`OrmJsonBindingSuite`, the last case): the mapper alone
writes `id` and `version`; with the ORM's binds on top the document is the same on server and client, with no
duplicate-binding problem; an application's own names still win. The ORM keeps its binds against an older mapper snapshot.