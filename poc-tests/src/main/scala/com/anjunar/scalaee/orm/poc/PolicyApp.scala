package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.cdi.inject.{Produces, Singleton}
import com.anjunar.scalaee.orm.cdi.CurrentSession
import com.anjunar.scalaee.orm.policy.OrmSharingFacts
import com.anjunar.scalaee.property.policy.Policy
import com.anjunar.scalaee.property.policy.testkit.KitCaller
import com.anjunar.scalaee.reflection.annotation.reflect

// Property Policy on Scala EE CDI through `scala-ee-property-policy-cdi` (A-PP3, A-P3): its `PolicyCaller` and its
// request-scoped `PolicySession` are the module's beans; the application gives its one policy and the ORM's store of
// sharings as the session's facts, over the request's ORM session. For PolicyCdiSuite.

/** The application's one policy. */
@reflect @Singleton object RowPolicyBeans:
  @Produces @Singleton def policy: Policy[KitCaller, UUID] = RowPolicy.policy

/** The store's sharings, bound to each request's policy session, read through the request's ORM session. */
@reflect @Singleton class RowSharings(current: CurrentSession) extends OrmSharingFacts(RowAccess.sharing, () => current.get)