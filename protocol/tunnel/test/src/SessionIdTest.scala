package com.worxbend.obsctl.protocol.tunnel

import java.security.SecureRandom
import wvlet.uni.test.*

class SessionIdTest extends UniTest:
  private val random = SecureRandom()

  test("a generated id is 32 lower-case hex digits") {
    SessionId.generate(random = random).text shouldMatch { case text if text.matches("[0-9a-f]{32}") => }
  }

  test("a generated id parses back to itself") {
    val sessionId = SessionId.generate(random = random)
    SessionId.parse(sessionId.text) shouldBe Some(sessionId)
  }

  test("two generated ids differ") {
    (SessionId.generate(random = random) == SessionId.generate(random = random)) shouldBe false
  }

  test("upper case is refused") {
    SessionId.parse(TunnelFixtures.sessionIdText.toUpperCase) shouldBe None
  }

  test("31 or 33 digits are refused") {
    SessionId.parse(TunnelFixtures.sessionIdText.drop(1)) shouldBe None
    SessionId.parse(s"${TunnelFixtures.sessionIdText}0") shouldBe None
  }

  test("a non-hex digit is refused") {
    SessionId.parse(s"g${TunnelFixtures.sessionIdText.drop(1)}") shouldBe None
  }

  test("surrounding whitespace is refused") {
    SessionId.parse(s" ${TunnelFixtures.sessionIdText}") shouldBe None
  }
