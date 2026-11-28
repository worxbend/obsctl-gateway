package com.worxbend.obsctl.protocol.tunnel

import com.worxbend.obsctl.protocol.tunnel.RelayMessage.*
import com.worxbend.obsctl.protocol.tunnel.TunnelFixtures.*
import wvlet.uni.test.*

class RelayMessageTest extends UniTest:
  private val limits = Limits(pingIntervalMs = 5000, sessionOpenTimeoutMs = 2000, maxMessageBytes = 4194304)

  private val samples: Seq[(String, RelayMessage)] = Seq(
    "Welcome"                             -> Welcome(limits = limits, gatewayCertificates = Set(relayCertificate)),
    "Welcome with no pins"                -> Welcome(limits = limits, gatewayCertificates = Set.empty),
    "OpenSession with eventSubscriptions" -> OpenSession(
      sessionId          = sessionId,
      rpcVersion         = 1,
      eventSubscriptions = Some(65615),
    ),
    "OpenSession with a mask beyond 32 bits" -> OpenSession(
      sessionId          = sessionId,
      rpcVersion         = 1,
      eventSubscriptions = Some(1L << 40),
    ),
    "OpenSession without eventSubscriptions" -> OpenSession(
      sessionId          = sessionId,
      rpcVersion         = 1,
      eventSubscriptions = None,
    ),
    "CancelSession" -> CancelSession(sessionId = sessionId),
    "TrustUpdate"   -> TrustUpdate(gatewayCertificates = Set(relayCertificate, nextRelayCertificate)),
    "HeartbeatAck"  -> HeartbeatAck,
    "Shutdown"      -> Shutdown(reason = ShutdownReason.Draining),
  )

  for (name, message) <- samples do
    test(s"$name round-trips") {
      RelayMessage.fromJson(message.toJson) shouldBe Right(message)
    }

  test("every message carries its SPEC 4.3 name as @type") {
    samples.map((_, message) => typeTag(message.toJson)).distinct.sorted shouldBe
      Seq("CancelSession", "HeartbeatAck", "OpenSession", "Shutdown", "TrustUpdate", "Welcome")
  }

  test("Welcome names its limits in camel case") {
    Welcome(limits = limits, gatewayCertificates = Set.empty).toJson shouldContain
      """"limits":{"pingIntervalMs":5000,"sessionOpenTimeoutMs":2000,"maxMessageBytes":4194304}"""
  }

  test("an absent eventSubscriptions decodes as None") {
    RelayMessage.fromJson(s"""{"@type":"OpenSession","sessionId":"$sessionIdText","rpcVersion":1}""") shouldBe
      Right(OpenSession(sessionId = sessionId, rpcVersion = 1, eventSubscriptions = None))
  }

  test("a null eventSubscriptions decodes as None") {
    RelayMessage.fromJson(
      s"""{"@type":"OpenSession","sessionId":"$sessionIdText","rpcVersion":1,"eventSubscriptions":null}"""
    ) shouldBe Right(OpenSession(sessionId = sessionId, rpcVersion = 1, eventSubscriptions = None))
  }

  test("an eventSubscriptions of 64 bits keeps every bit") {
    RelayMessage.fromJson(
      s"""{"@type":"OpenSession","sessionId":"$sessionIdText","rpcVersion":1,"eventSubscriptions":${Long.MaxValue}}"""
    ) shouldBe Right(OpenSession(sessionId = sessionId, rpcVersion = 1, eventSubscriptions = Some(Long.MaxValue)))
  }

  test("an unknown message type is a decode error naming the type") {
    RelayMessage.fromJson("""{"@type":"Bogus"}""") shouldMatch { case Left(ControlDecodeError.Malformed(message)) =>
      message shouldContain "'Bogus'"
    }
  }

  test("an agent message is an unknown type to the relay message decoder") {
    RelayMessage.fromJson(AgentMessage.Heartbeat.toJson) shouldMatch {
      case Left(ControlDecodeError.Malformed(message)) =>
        message shouldContain "'Heartbeat'"
    }
  }

  test("a missing limit is a decode error naming the field") {
    RelayMessage.fromJson(
      """{"@type":"Welcome","limits":{"pingIntervalMs":5000,"maxMessageBytes":1},"gatewayCertificates":[]}"""
    ) shouldMatch { case Left(ControlDecodeError.Malformed(message)) => message shouldContain "'sessionOpenTimeoutMs'" }
  }

  test("a limit beyond Int is a decode error") {
    RelayMessage.fromJson(
      """{"@type":"Welcome","limits":{"pingIntervalMs":5000,"sessionOpenTimeoutMs":2000,"maxMessageBytes":99999999999},"gatewayCertificates":[]}"""
    ).isLeft shouldBe true
  }

  // SPEC 4.3: each limit must be positive.
  for
    field <- Seq("pingIntervalMs", "sessionOpenTimeoutMs", "maxMessageBytes")
    value <- Seq(0, -1)
  do
    test(s"a $field of $value is a decode error naming the field") {
      val values = Map("pingIntervalMs" -> 5000, "sessionOpenTimeoutMs" -> 2000, "maxMessageBytes" -> 4194304)
        .updated(field, value)
        .map((name, number) => s""""$name":$number""")
        .mkString(",")
      RelayMessage.fromJson(s"""{"@type":"Welcome","limits":{$values},"gatewayCertificates":[]}""") shouldMatch {
        case Left(ControlDecodeError.Malformed(message)) => message shouldContain s"'$field'"
      }
    }

  test("a null limits is a decode error naming the field") {
    RelayMessage.fromJson("""{"@type":"Welcome","limits":null,"gatewayCertificates":[]}""") shouldMatch {
      case Left(ControlDecodeError.Malformed(message)) => message shouldContain "'limits'"
    }
  }

  for limitsValue <- Seq("5", "\"fast\"", "[]") do
    test(s"a limits of $limitsValue is a decode error") {
      RelayMessage.fromJson(s"""{"@type":"Welcome","limits":$limitsValue,"gatewayCertificates":[]}""") shouldMatch {
        case Left(ControlDecodeError.Malformed(_)) =>
      }
    }

  test("the smallest positive limits decode") {
    val smallest = Limits(pingIntervalMs = 1, sessionOpenTimeoutMs = 1, maxMessageBytes = 1)
    RelayMessage.fromJson(Welcome(limits = smallest, gatewayCertificates = Set.empty).toJson) shouldBe
      Right(Welcome(limits = smallest, gatewayCertificates = Set.empty))
  }

  test("an unknown shutdown reason is a decode error") {
    RelayMessage.fromJson("""{"@type":"Shutdown","reason":"Bored"}""").isLeft shouldBe true
  }

  private def typeTag(json: String): String =
    """"@type":"([A-Za-z]+)"""".r.findFirstMatchIn(json).map(_.group(1)).getOrElse("")
