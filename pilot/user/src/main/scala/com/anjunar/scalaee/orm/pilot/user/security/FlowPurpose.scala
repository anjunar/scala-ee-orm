package com.anjunar.scalaee.orm.pilot.user.security

import java.time.Duration

import com.anjunar.scalaee.reflection.annotation.reflect

/** Every short-lived secret of a security flow has a purpose. The purpose fixes how long the secret lives and what it
  * looks like; a secret issued for one purpose is never accepted for another. A column of `text` with a check (3.4);
  * the application's `extends Enum[FlowPurpose]` (a Java enum, for `@Enumerated`) is not needed.
  */
@reflect
enum FlowPurpose(val lifetime: Duration, val secret: FlowSecret):
  case PasskeySignIn       extends FlowPurpose(Duration.ofSeconds(60), FlowSecret.Challenge)
  case PasskeyRegistration extends FlowPurpose(Duration.ofSeconds(60), FlowSecret.Challenge)
  case EmailConfirmation   extends FlowPurpose(Duration.ofDays(2), FlowSecret.Code)
  case PasswordReset       extends FlowPurpose(Duration.ofMinutes(30), FlowSecret.Link)
