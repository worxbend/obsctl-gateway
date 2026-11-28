package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{PasswordVerifier, Salt}

object GatewayPassword:
  /** A `ws://` handshake seen on the path allows offline guessing, so a short password is refused (SPEC 4.5). */
  val MinimumLength: Int = 16

  def verifier(password: Sensitive[String], salt: Salt): Either[RelayConfigError, PasswordVerifier] =
    val text = password.reveal
    Either.cond(
      text.codePointCount(0, text.length) >= MinimumLength,
      PasswordVerifier(password                       = password, salt = salt),
      RelayConfigError.PasswordTooShort(minimumLength = MinimumLength),
    )
