package com.anjunar.scalaee.orm.pilot.user

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

@SchemaId("565347e2") @Discriminator("TwitchCredential")
final class TwitchCredential extends Credential:
  @SchemaId("56820b94") @Column(length = 32) @Unique val twitchUserId = Property("")

object TwitchCredential:
  /** The account whose Twitch credential has `id`: a variant's member through `as` (WP15, F-UP9), then the credential
    * in the account.
    */
  def byTwitchId(id: String)(using s: Session): Option[(User, TwitchCredential)] =
    s.query[User].where(u => exists(u.emails.each.credentials.each.as[TwitchCredential](_.twitchUserId === id))).option.flatMap { u =>
      UserAdministration.credentials(u).collectFirst { case c: TwitchCredential if c.twitchUserId.get == id => (u, c) }
    }
