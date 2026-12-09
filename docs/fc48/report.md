# F-C4-8: `@NotNull` on a reference

Done 2026-12-09, draft 0.60. Found by the stack's port (C4.4, `ANJUNAR-STACK-PLAN.md` F-C4-8): `@NotNull` on a
`Property[Ref[T]]` passed `Ref.empty`, because Validation reads the holder's value and an empty reference is an object.
`ShopProduct.shop`, and in the group `Publication` `GalleryItem.image` and `YouTubeItem.poster`, were no longer refused
when empty, as Hibernate's `@NotNull Media image` was.

**The fix, in `scala-ee-orm-validation`, with no change to Validation:** Validation's `ValueAccess` SPI is the seam.
`OrmValidation.valueAccess` reads as `PropertyValueAccess.default` does, and an empty `Ref` as absent: `null` for a
`Ref` member, `None` for `Some(Ref.empty)` (a class the ORM does not map; the ORM maps no `Option[Ref]`, an empty `Ref` is its absent reference). Validation's rules for absent values then apply (Q-V5, `isValidAbsent`):
`@NotNull` refuses it in its groups, `@Null` accepts it, every other constraint passes it. `OrmValidation.factory()`
installs it; a factory built elsewhere (the stack's `StackJson.validatorFactory`) installs it with
`builder.valueAccess(OrmValidation.valueAccess)` beside `traversal(OrmValidation.traversal)`. A `Ref` is still never
followed (the traversal is unchanged).

Tests: `FC48Suite` over `FC48Model.scala` (the stack's three cases: a product's shop in `Default`, a gallery item's image
and a video's poster in a publication group; `@Null`; the violation's path as WP8's `PropertyPath`; the
save hook), with `Wp8Suite` and `ValidationSuite` unchanged.