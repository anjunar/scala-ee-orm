package com.anjunar.scalaee.orm.policy

import java.util.UUID

import com.anjunar.scalaee.orm.Session
import com.anjunar.scalaee.property.policy.{Fact, FactLoader, PolicySession, Sharing, SharingKey}
import com.anjunar.scalaee.property.policy.cdi.PolicyFacts
import com.anjunar.scalaee.reflection.annotation.reflect

/** The ORM's store of sharings ([[PolicySharings]]) as the facts of each request's policy session, for an application on
  * Scala EE CDI with `scala-ee-property-policy-cdi` (1.1; its `PolicyFacts`). A fact is compared by identity, so the
  * application names its vocabulary's `sharing`, and gives the session the store reads, usually the request's:
  *
  * {{{
  * @reflect @Singleton class Sharings(current: CurrentSession) extends OrmSharingFacts(Access.sharing, () => current.get)
  * }}}
  *
  * `session` is called when the policy loads, inside the request, not when the bean is made: a singleton bean reads
  * each request's own session. One statement per `prepare`, by primary key, as [[PolicySharings.loader]].
  */
@reflect class OrmSharingFacts(fact: Fact[SharingKey[UUID], Sharing[UUID]], session: () => Session) extends PolicyFacts:
  private val loader: FactLoader[SharingKey[UUID], Sharing[UUID]] = new FactLoader[SharingKey[UUID], Sharing[UUID]]:
    def load(questions: Set[SharingKey[UUID]]): Map[SharingKey[UUID], Sharing[UUID]] =
      PolicySharings.loader(using session()).load(questions)

  /** Binds the store's loader to `policySession` for the vocabulary's fact. */
  def bind(policySession: PolicySession): Unit =
    val _ = policySession.using(fact, loader)