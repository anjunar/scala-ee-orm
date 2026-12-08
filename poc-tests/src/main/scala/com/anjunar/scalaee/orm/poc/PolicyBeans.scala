package com.anjunar.scalaee.orm.poc

import java.util.UUID

import com.anjunar.scalaee.cdi.context.RequestScoped
import com.anjunar.scalaee.cdi.inject.{Produces, Singleton}
import com.anjunar.scalaee.property.policy.PolicySession
import com.anjunar.scalaee.property.policy.testkit.KitCaller
import com.anjunar.scalaee.reflection.annotation.reflect

// Property Policy's A-PP3 (policy 11.4): a request-scoped `PolicySession` made by a producer, reached through the
// trait's client proxy, with its generic methods and default arguments. For PolicyCdiSuite.

/** Who calls in the current request. */
@reflect @RequestScoped class PolicyCaller:
  private var signedIn: Option[UUID] = None
  def signIn(member: UUID): Unit     = signedIn = Some(member)
  def member: Option[UUID]           = signedIn

/** The request's policy session, as policy 11.4 sketches it. */
@reflect @Singleton object PolicySessions:
  @Produces @RequestScoped def session(caller: PolicyCaller): PolicySession =
    RowPolicy.policy.session(KitCaller(caller.member.fold("anonymous")(_.toString), caller.member))
