package com.anjunar.scalaee.orm.pilot.user.platform

import com.anjunar.scalaee.orm.*

/** The stand-in of the application's `AbstractEntity`: its `@TenantId tenant` is the ORM's own column of a
  * `@TenantScoped` aggregate (8.1), in every table of the aggregate, the owned ones too.
  */
@TenantScoped
abstract class AbstractEntity extends AbstractGlobalEntity
