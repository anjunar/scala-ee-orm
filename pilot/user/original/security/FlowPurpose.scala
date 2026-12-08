package com.anjunar.stack.user.security

import java.time.Duration
import java.lang.Enum

/**
 * Every short-lived secret of a security flow has a purpose. The purpose fixes how long the secret
 * lives and what it looks like; a secret issued for one purpose is never accepted for another.
 */
enum FlowPurpose(val lifetime: Duration, val secret: FlowSecret) extends Enum[FlowPurpose] {
  case PasskeySignIn extends FlowPurpose(Duration.ofSeconds(60), FlowSecret.Challenge)
  case PasskeyRegistration extends FlowPurpose(Duration.ofSeconds(60), FlowSecret.Challenge)
  case EmailConfirmation extends FlowPurpose(Duration.ofDays(2), FlowSecret.Code)
  case PasswordReset extends FlowPurpose(Duration.ofMinutes(30), FlowSecret.Link)
}
