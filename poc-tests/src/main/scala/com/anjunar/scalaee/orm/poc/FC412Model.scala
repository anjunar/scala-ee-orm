package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

// The tenant filters of `rows(sql"…".from[T])` inlined (CHANGELOG 1.1, the stack's monitoring): a page visit with an
// indexed period column, read by a self-join and a correlated `not exists`.

@Table("fc412_visit") @TenantScoped
final class Fc412Visit extends Root:
  val visitor              = Property("")
  @Index val startedAt     = Property(0L)
