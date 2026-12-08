package com.anjunar.scalaee.orm.spi

import com.anjunar.scalaee.orm.Root

/** Validation before a save (8.3): called for every root `save` and `saveAll` are given, before the diff and before
  * any SQL; a violation is thrown and nothing is written. It covers exactly the aggregate (the root and what it owns)
  * and follows no `Ref`. Scala EE Validation plugs in here (phase 4, XR-V4); without one nothing is checked.
  */
trait Validator:
  def validate(root: Root): Unit

object Validator:
  val none: Validator = _ => ()
