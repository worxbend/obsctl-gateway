package com.worxbend.obsctl.protocol.obs

import com.worxbend.obs.websocket.client.protocol.Authentication
import com.worxbend.obsctl.kernel.Sensitive
import java.nio.charset.StandardCharsets.UTF_8
import java.security.SecureRandom
import java.util.Base64
import scala.util.Random
import wvlet.uni.test.*

class PasswordVerifierTest extends UniTest:
  // SPEC 5 reference vector.
  private val password       = Sensitive("supersecretpassword")
  private val salt           = Salt("lM1GncleQOaCu9lT1yeUZhFYnqhsLLP1G5lAGo3ixaI=")
  private val challenge      = Challenge("+IxH4CnCiqpX1rM9scsNynZzbOe4KhDeYcTNS3PDaeY=")
  private val secret         = "H1IfVz1pSREUQzbFTVnX/Tyb+gMhMik5x7yUBCY0PTs="
  private val authentication = "1Ct943GAT+6YQUUX47Ia/ncufilbe6+oD6lY+5kaCu4="

  private val RandomRounds = 200

  test("the reference vector gives the reference secret") {
    ObsAuthentication.secret(password = password, salt = salt).reveal shouldBe secret
  }

  test("the reference vector gives the reference authentication") {
    ObsAuthentication.respond(
      password   = password,
      parameters = AuthenticationParameters(challenge = challenge, salt = salt),
    ) shouldBe authentication
  }

  test("the verifier accepts the reference authentication") {
    PasswordVerifier(password = password, salt = salt).matches(
      authentication = Some(authentication),
      challenge      = challenge,
    ) shouldBe true
  }

  test("the verifier keeps the salt it was given") {
    PasswordVerifier(password = password, salt = salt).salt shouldBe salt
  }

  test("the response equals the protocol library's Authentication.compute for random inputs") {
    val random       = SecureRandom()
    val text         = Random(random.nextLong())
    val disagreement = (1 to RandomRounds).find: _ =>
      val plain      = text.nextString(text.between(1, 64))
      val parameters = AuthenticationParameters(challenge = Challenge.random(random), salt = Salt.random(random))
      val expected   = Authentication.compute(
        password  = plain.getBytes(UTF_8),
        salt      = parameters.salt.text,
        challenge = parameters.challenge.text,
      )
      val response = ObsAuthentication.respond(password = Sensitive(plain), parameters = parameters)
      val verified = PasswordVerifier(password = Sensitive(plain), salt = parameters.salt)
        .matches(authentication = Some(expected), challenge = parameters.challenge)
      response != expected || !verified
    disagreement shouldBe None
  }

  test("a wrong authentication does not match") {
    PasswordVerifier(password = password, salt = salt).matches(
      authentication = Some("Dj6cLS+jrNA0HpCArRg0Z/Fc+YHdt2FQfAvgD1mip6Y="),
      challenge      = challenge,
    ) shouldBe false
  }

  test("a missing authentication does not match") {
    PasswordVerifier(password = password, salt = salt).matches(authentication = None, challenge = challenge) shouldBe
      false
  }

  test("the empty authentication does not match") {
    PasswordVerifier(
      password = password,
      salt     = salt,
    ).matches(authentication = Some(""), challenge = challenge) shouldBe
      false
  }

  test("an authentication computed for another challenge does not match") {
    PasswordVerifier(password = password, salt = salt).matches(
      authentication = Some(authentication),
      challenge      = Challenge.random(SecureRandom()),
    ) shouldBe false
  }

  test("a verifier with another salt does not match") {
    PasswordVerifier(password = password, salt = Salt.random(SecureRandom())).matches(
      authentication = Some(authentication),
      challenge      = challenge,
    ) shouldBe false
  }

  test("a random challenge is 32 bytes as Base64") {
    Base64.getDecoder.decode(Challenge.random(SecureRandom()).text).length shouldBe 32
  }

  test("a random salt is 32 bytes as Base64") {
    Base64.getDecoder.decode(Salt.random(SecureRandom()).text).length shouldBe 32
  }

  test("two random challenges differ") {
    val random = SecureRandom()
    (Challenge.random(random) == Challenge.random(random)) shouldBe false
  }

  test("the verifier does not print the password or the secret") {
    val printed = PasswordVerifier(password = password, salt = salt).toString
    (printed.contains(password.reveal) || printed.contains(secret)) shouldBe false
  }
