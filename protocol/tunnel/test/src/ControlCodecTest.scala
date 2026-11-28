package com.worxbend.obsctl.protocol.tunnel

import wvlet.uni.test.*

class ControlCodecTest extends UniTest:
  private val DeepLevels = 100000

  private def nested(levels: Int): String = s"""{"@type":"Heartbeat","x":${"[" * levels}${"]" * levels}}"""

  test("a frame nested 100,000 levels deep is a decode error") {
    AgentMessage.fromJson(nested(levels = DeepLevels)) shouldMatch { case Left(ControlDecodeError.Malformed(_)) => }
  }

  test("a frame nested 100,000 levels deep is a decode error for the relay decoder too") {
    RelayMessage.fromJson(nested(levels = DeepLevels)) shouldMatch { case Left(ControlDecodeError.Malformed(_)) => }
  }

  test("objects nested 100,000 levels deep are a decode error") {
    val text = s"""{"@type":"Heartbeat","x":${"""{"a":""" * DeepLevels}1${"}" * DeepLevels}}"""
    AgentMessage.fromJson(text) shouldMatch { case Left(ControlDecodeError.Malformed(_)) => }
  }

  test("a frame nested 32 levels deep decodes") {
    AgentMessage.fromJson(nested(levels = 31)) shouldBe Right(AgentMessage.Heartbeat)
  }

  test("a frame nested 33 levels deep is a decode error naming the limit") {
    AgentMessage.fromJson(nested(levels = 32)) shouldMatch { case Left(ControlDecodeError.Malformed(message)) =>
      message shouldContain "32"
    }
  }

  test("brackets inside a string do not count as nesting") {
    AgentMessage.fromJson(helloWithAgentVersion(jsonText = "[{" * DeepLevels)).isRight shouldBe true
  }

  test("an escaped quote does not end a string early") {
    AgentMessage.fromJson(helloWithAgentVersion(jsonText = "\\\"" + "[" * DeepLevels)).isRight shouldBe true
  }

  test("an escaped backslash at the end of a string does not hide the nesting after it") {
    val text = s"""{"@type":"Heartbeat","x":"\\\\","y":${"[" * DeepLevels}${"]" * DeepLevels}}"""
    AgentMessage.fromJson(text) shouldMatch { case Left(ControlDecodeError.Malformed(_)) => }
  }

  private def helloWithAgentVersion(jsonText: String): String =
    s"""{"@type":"AgentHello","protocolVersion":1,"agentVersion":"$jsonText","obs":{"reachable":false}}"""
