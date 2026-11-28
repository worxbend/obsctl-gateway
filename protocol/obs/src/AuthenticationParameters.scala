package com.worxbend.obsctl.protocol.obs

import java.security.SecureRandom
import java.util.Base64

/** The per-connection challenge of a Hello, as Base64 text. */
opaque type Challenge = String

object Challenge:
  def apply(text: String): Challenge = text

  def random(random: SecureRandom): Challenge = RandomText.base64(random = random)

  extension (challenge: Challenge) def text: String = challenge

/** The salt of a Hello, as Base64 text; fixed for as long as the password is. */
opaque type Salt = String

object Salt:
  def apply(text: String): Salt = text

  def random(random: SecureRandom): Salt = RandomText.base64(random = random)

  extension (salt: Salt) def text: String = salt

/** The `authentication` object of a Hello: present when the server requires a password. */
final case class AuthenticationParameters(challenge: Challenge, salt: Salt)

private object RandomText:
  private val ByteCount = 32

  def base64(random: SecureRandom): String =
    val bytes = Array.ofDim[Byte](ByteCount)
    random.nextBytes(bytes)
    Base64.getEncoder.encodeToString(bytes)
