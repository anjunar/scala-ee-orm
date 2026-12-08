package com.anjunar.stack.user.security

import java.time.Duration

/** How a secret is presented to its owner. */
enum FlowSecret {

  /** 32 random bytes signed by an authenticator, never shown to the person. */
  case Challenge

  /** Six digits typed in by the person. */
  case Code

  /** 32 random bytes in a link, URL-safe Base64. */
  case Link
}
