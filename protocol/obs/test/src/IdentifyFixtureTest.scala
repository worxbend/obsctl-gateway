package com.worxbend.obsctl.protocol.obs

import com.worxbend.obsctl.kernel.Sensitive
import java.security.SecureRandom
import wvlet.uni.test.*

class IdentifyFixtureTest extends UniTest:
  private val password = Sensitive("fixture-gateway-password")
  private val random   = SecureRandom()

  test("there is one fixture per client of SPEC 10") {
    IdentifyFixture.all.map(_.client) shouldBe
      List("obsctl", "obsctl-rs", "obs-stats", "scenedeck", "scenedeck-android", "macropad-obs")
  }

  test("every fixture holds the authentication placeholder") {
    IdentifyFixture.all.filterNot(_.template.contains(IdentifyFixture.Placeholder)).map(_.client) shouldBe Nil
  }

  IdentifyFixture.all.foreach: fixture =>
    test(s"the ${fixture.client} fixture decodes with authentication computed for a live challenge") {
      val salt       = Salt.random(random)
      val parameters = AuthenticationParameters(challenge = Challenge.random(random), salt = salt)
      val response   = ObsAuthentication.respond(password = password, parameters = parameters)
      val identify   = HandshakeCodec.decodeIdentify(fixture.frame(authentication = response))
      identify shouldBe Right(
        Identify(rpcVersion = 1, authentication = Some(response), eventSubscriptions = Some(fixture.eventSubscriptions))
      )
      PasswordVerifier(password = password, salt = salt).matches(
        authentication = identify.toOption.flatMap(_.authentication),
        challenge      = parameters.challenge,
      ) shouldBe true
    }
