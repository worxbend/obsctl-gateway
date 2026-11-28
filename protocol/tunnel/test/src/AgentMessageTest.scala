package com.worxbend.obsctl.protocol.tunnel

import com.worxbend.obsctl.protocol.tunnel.AgentMessage.*
import com.worxbend.obsctl.protocol.tunnel.TunnelFixtures.*
import wvlet.uni.test.*

class AgentMessageTest extends UniTest:
  private val samples: Seq[(String, AgentMessage)] = Seq(
    "AgentHello with OBS versions" -> AgentHello(
      protocolVersion = TunnelProtocol.Version,
      agentVersion    = "0.1.0",
      obs             = reachable,
    ),
    "AgentHello without OBS versions" -> AgentHello(
      protocolVersion = TunnelProtocol.Version,
      agentVersion    = "0.1.0",
      obs             = neverReached,
    ),
    "ObsStatusChanged with OBS versions"    -> ObsStatusChanged(obs = reachable),
    "ObsStatusChanged without OBS versions" -> ObsStatusChanged(obs = neverReached),
    "SessionReady"                          -> SessionReady(sessionId = sessionId, negotiatedRpcVersion = 1),
    "SessionEnded with OBS's code"          ->
      SessionEnded(sessionId = sessionId, code = Some(4008), reason = "second Identify"),
    "SessionEnded without a code" -> SessionEnded(sessionId = sessionId, code = None, reason = ""),
    "TrustAck with two pins"      -> TrustAck(gatewayCertificates = Set(relayCertificate, nextRelayCertificate)),
    "TrustAck with no pins"       -> TrustAck(gatewayCertificates = Set.empty),
    "Heartbeat"                   -> Heartbeat,
  ) ++ SessionFailure.values.toSeq.map(reason =>
    s"SessionFailed for $reason" -> SessionFailed(sessionId = sessionId, reason = reason)
  )

  for (name, message) <- samples do
    test(s"$name round-trips") {
      AgentMessage.fromJson(message.toJson) shouldBe Right(message)
    }

  test("every message carries its SPEC 4.3 name as @type") {
    samples.map((_, message) => typeTag(message.toJson)).distinct.sorted shouldBe
      Seq("AgentHello", "Heartbeat", "ObsStatusChanged", "SessionEnded", "SessionFailed", "SessionReady", "TrustAck")
  }

  test("absent OBS versions decode as None") {
    AgentMessage.fromJson("""{"@type":"ObsStatusChanged","obs":{"reachable":false}}""") shouldBe
      Right(ObsStatusChanged(obs = neverReached))
  }

  test("an absent or null SessionEnded code decodes as None") {
    for codeField <- Seq("", ""","code":null""") do
      AgentMessage.fromJson(
        s"""{"@type":"SessionEnded","sessionId":"$sessionIdText"$codeField,"reason":"gone"}"""
      ) shouldBe
        Right(SessionEnded(sessionId = sessionId, code = None, reason = "gone"))
  }

  test("a SessionEnded without a reason is a decode error naming the field") {
    AgentMessage.fromJson(s"""{"@type":"SessionEnded","sessionId":"$sessionIdText","code":1000}""") shouldMatch {
      case Left(ControlDecodeError.Malformed(message)) => message shouldContain "'reason'"
    }
  }

  test("an unknown message type is a decode error naming the type") {
    AgentMessage.fromJson("""{"@type":"Bogus"}""") shouldMatch { case Left(ControlDecodeError.Malformed(message)) =>
      message shouldContain "'Bogus'"
    }
  }

  test("a relay message is an unknown type to the agent message decoder") {
    AgentMessage.fromJson(RelayMessage.HeartbeatAck.toJson) shouldMatch {
      case Left(ControlDecodeError.Malformed(message)) =>
        message shouldContain "'HeartbeatAck'"
    }
  }

  test("a message without @type is a decode error") {
    AgentMessage.fromJson(s"""{"sessionId":"$sessionIdText","negotiatedRpcVersion":1}""").isLeft shouldBe true
  }

  test("a missing required field is a decode error naming the field") {
    AgentMessage.fromJson("""{"@type":"SessionReady","negotiatedRpcVersion":1}""") shouldMatch {
      case Left(ControlDecodeError.Malformed(message)) => message shouldContain "'sessionId'"
    }
  }

  test("an unknown failure reason is a decode error") {
    AgentMessage.fromJson(s"""{"@type":"SessionFailed","sessionId":"$sessionIdText","reason":"Nope"}""").isLeft shouldBe
      true
  }

  test("a malformed session id is a decode error") {
    AgentMessage.fromJson("""{"@type":"SessionReady","sessionId":"zz","negotiatedRpcVersion":1}""").isLeft shouldBe
      true
  }

  test("a malformed pin is a decode error") {
    AgentMessage.fromJson("""{"@type":"TrustAck","gatewayCertificates":["sha256:00"]}""").isLeft shouldBe true
  }

  test("an integer beyond Int is a decode error") {
    AgentMessage.fromJson(
      s"""{"@type":"SessionReady","sessionId":"$sessionIdText","negotiatedRpcVersion":99999999999}"""
    ) shouldMatch { case Left(ControlDecodeError.Malformed(_)) => }
  }

  test("an integer beyond Long is a decode error") {
    AgentMessage.fromJson(
      s"""{"@type":"SessionReady","sessionId":"$sessionIdText","negotiatedRpcVersion":123456789012345678901234567890}"""
    ).isLeft shouldBe true
  }

  test("text that is not JSON is a decode error") {
    AgentMessage.fromJson("{") shouldMatch { case Left(ControlDecodeError.NotJson(_)) => }
    AgentMessage.fromJson("") shouldMatch { case Left(ControlDecodeError.NotJson(_)) => }
  }

  test("a JSON value that is not an object is a decode error") {
    for text <- Seq("null", "[]", "42", "\"Heartbeat\"") do
      AgentMessage.fromJson(text) shouldBe Left(ControlDecodeError.NotAnObject)
  }

  private def typeTag(json: String): String =
    """"@type":"([A-Za-z]+)"""".r.findFirstMatchIn(json).map(_.group(1)).getOrElse("")
