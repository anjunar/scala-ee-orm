package com.anjunar.stack.user

import jakarta.persistence.EntityManager
import com.anjunar.hibernateddl.hibernate.annotation.SchemaId
import com.anjunar.stack.platform.hibernate.RepositoryContext
import jakarta.persistence.{Column, DiscriminatorValue, Entity}
import jakarta.validation.constraints.NotBlank
import scala.compiletime.uninitialized

@Entity
@SchemaId("565347e2")
@DiscriminatorValue("TwitchCredential")
class TwitchCredential extends Credential {
  @NotBlank
  @Column(name = "twitch_user_id", length = 32)
  @SchemaId("56820b94")
  var twitchUserId: String = uninitialized
}

object TwitchCredential extends RepositoryContext[TwitchCredential] {
  def byTwitchId(id: String)(using entityManager: EntityManager): TwitchCredential = entityManager
    .createQuery(
      "select distinct c from TwitchCredential c join fetch c.email e join fetch e.user where c.twitchUserId = :id",
      classOf[TwitchCredential]
    )
    .setParameter("id", id)
    .getResultStream
    .findFirst()
    .orElse(null)
}
