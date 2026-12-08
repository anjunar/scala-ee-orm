package com.anjunar.scalaee.orm.pilot.user.security

import java.nio.charset.StandardCharsets
import java.security.{MessageDigest, SecureRandom}
import java.util

object FlowSecrets {

  private val random = new SecureRandom()

  def bytes(): Array[Byte] = {
    val value = new Array[Byte](32)
    random.nextBytes(value)
    value
  }

  def generate(secret: FlowSecret): String =
    secret match {
      case FlowSecret.Code =>
        f"${random.nextInt(1000000)}%06d"
      case FlowSecret.Link | FlowSecret.Challenge =>
        util.Base64.getUrlEncoder.withoutPadding().encodeToString(bytes())
    }

  def hash(value: String): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(Option(value).map(_.trim).getOrElse("").getBytes(StandardCharsets.UTF_8))
      .map(byte => f"${byte & 0xff}%02x")
      .mkString

}
