package com.worxbend.obsctl.protocol.obs

import com.worxbend.obsctl.kernel.Sensitive
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** Checks a client's `authentication` (SPEC 5). Keeps only the secret derived from password and salt. */
final class PasswordVerifier private (val salt: Salt, secret: Sensitive[String]):
  /** Constant-time in the content of `authentication`, so timing does not reveal how much of it was right. */
  def matches(authentication: Option[String], challenge: Challenge): Boolean =
    authentication.exists: candidate =>
      val expected = ObsAuthentication.response(secret = secret, challenge = challenge)
      MessageDigest.isEqual(expected.getBytes(UTF_8), candidate.getBytes(UTF_8))

object PasswordVerifier:
  def apply(password: Sensitive[String], salt: Salt): PasswordVerifier =
    new PasswordVerifier(salt = salt, secret = ObsAuthentication.secret(password = password, salt = salt))
