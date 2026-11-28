package com.worxbend.obsctl.protocol.obs

import com.worxbend.obsctl.kernel.Sensitive
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.Base64

/** The OBS challenge response: `base64(sha256(base64(sha256(password + salt)) + challenge))`. */
object ObsAuthentication:
  /** The `authentication` a client puts in its Identify. */
  def respond(password: Sensitive[String], parameters: AuthenticationParameters): String =
    response(secret = secret(password = password, salt = parameters.salt), challenge = parameters.challenge)

  /** Password-equivalent for this salt, so it stays `Sensitive`. */
  private[obs] def secret(password: Sensitive[String], salt: Salt): Sensitive[String] =
    Sensitive(sha256Base64(text = password.reveal + salt.text))

  private[obs] def response(secret: Sensitive[String], challenge: Challenge): String =
    sha256Base64(text = secret.reveal + challenge.text)

  private def sha256Base64(text: String): String =
    Base64.getEncoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)))
