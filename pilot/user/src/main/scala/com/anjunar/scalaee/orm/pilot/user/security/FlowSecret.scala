package com.anjunar.scalaee.orm.pilot.user.security

import com.anjunar.scalaee.reflection.annotation.reflect

/** How a secret is presented to its owner. */
@reflect
enum FlowSecret:
  /** 32 random bytes signed by an authenticator, never shown to the person. */
  case Challenge
  /** Six digits typed in by the person. */
  case Code
  /** 32 random bytes in a link, URL-safe Base64. */
  case Link
