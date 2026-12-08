package com.anjunar.scalaee.orm.pilot.user

import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.pilot.user.platform.Rows
import com.anjunar.scalaee.property.Property

@SchemaId("565347e2") @Discriminator("TwitchCredential")
final class TwitchCredential extends Credential:
  @SchemaId("56820b94") @Column(length = 32) @Unique val twitchUserId = Property("")

object TwitchCredential:
  /** A variant's member is no path from the root (`u.emails.each.credentials.each` is a `Credential`; A-O8, F-UP9): the
    * account is found in SQL, the credential in it.
    */
  def byTwitchId(id: String)(using s: Session): Option[(User, TwitchCredential)] =
    val owners = s.rows(
      sql"""select e.user_id from "Core#Credential" c join "Core#Email" e on e.id = c.e_mail_id
            where c.dtype = 'TwitchCredential' and c.twitch_user_id = ${id}""".from[User]
    ).map(Rows.uuid(_, "user_id")).distinct
    owners.headOption.map(s.get[User](_)).flatMap { u =>
      UserAdministration.credentials(u).collectFirst { case c: TwitchCredential if c.twitchUserId.get == id => (u, c) }
    }
