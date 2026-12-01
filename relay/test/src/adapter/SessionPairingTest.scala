package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, Identified, ObsAuthentication}
import com.worxbend.obsctl.protocol.tunnel.{
  AgentMessage,
  ObsStatus,
  RelayMessage,
  SessionFailure,
  SessionId,
  TunnelProtocol,
}
import com.worxbend.obsctl.relay.RelayConfigFixture.{load, AgentText, LaptopText, LoopbackYaml, Password}
import com.worxbend.obsctl.relay.RelayDesign
import java.security.SecureRandom
import scala.util.Using
import wvlet.uni.test.*

/** The relay's own design against a scripted agent and a raw client, on loopback (SPEC 10, Component). */
class SessionPairingTest extends UniTest:
  private val Data       = TunnelProtocol.Routes.Data
  private val ClientCert = TunnelProtocol.Headers.ClientCert
  private val Session    = TunnelProtocol.Headers.Session

  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )

  // Spacing, key order, escapes and non-ASCII text a parser would not keep: they must arrive exactly as sent.
  private val EarlyEvent =
    """{ "op" : 5,"d":{"eventType":"CurrentProgramSceneChanged","eventIntent":4,"eventData":{"sceneName":"Szene ü 🎬"}}}"""
  private val Request  = """{"d":{"requestId":"1","requestType":"GetVersion","requestData":{"x":"é"}},  "op":6}"""
  private val Response = """{"op":7,"d":{"requestId":"1","requestStatus":{"result":true,"code":100},"x":1.50}}"""

  private val identified  = HandshakeCodec.encodeIdentified(identified = Identified(negotiatedRpcVersion = 1))
  private val unavailable = Closed(code = 1011, reason = "the OBS session could not be opened")

  final private case class Stack(plainPort: Int, tlsPort: Int, agent: ScriptedAgent)

  /** The relay with a greeted scripted agent; the agent is welcomed before `body` runs. */
  private def withStack[A](yaml: String)(body: Stack => A): A =
    RelayDesign.of(config = load(yaml = yaml)).withSession { session =>
      val ports = session.build[RelayListeners].ports.getOrElse(throw AssertionError("the listeners did not start"))
      val agent = ScriptedAgent.connect(port = ports.tls, certificate = AgentText)
      try
        agent.send(message =
          AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = "0.1.0", obs = obsUp)
        )
        agent.nextMessage() shouldMatch { case _: RelayMessage.Welcome => }
        body(
          Stack(
            plainPort = ports.plain.getOrElse(throw AssertionError("the plain listener did not start")),
            tlsPort   = ports.tls,
            agent     = agent,
          )
        )
      finally agent.close()
    }

  private def withStack[A](body: Stack => A): A = withStack(yaml = LoopbackYaml)(body)

  /** A client on the plain door that has sent a correct Identify; `extra` is added to its `d`. */
  private def identifiedClient(stack: Stack, extra: String): RawClient =
    val client = RawUpgrade.open(port = stack.plainPort, path = TunnelProtocol.Routes.Client, headers = Seq.empty)
    val hello  =
      HandshakeCodec.decodeHello(text = client.nextText()).fold(error => throw AssertionError(error.toString), identity)
    val response = ObsAuthentication.respond(
      password   = Sensitive(Password),
      parameters = hello.authentication.getOrElse(throw AssertionError("the relay's Hello asks for no password")),
    )
    client.sendText(s"""{"op":1,"d":{"rpcVersion":1,"authentication":"$response"$extra}}""")
    client

  private def identifiedClient(stack: Stack): RawClient =
    identifiedClient(stack = stack, extra = ""","eventSubscriptions":33""")

  private def dataStatus(stack: Stack, headers: Seq[(String, String)]): Int =
    RawUpgrade.status(port = stack.tlsPort, path = Data, headers = headers)

  private def asAgent(sessionId: SessionId): Seq[(String, String)] =
    Seq(ClientCert -> AgentText, Session -> sessionId.text)

  test("frames arrive byte-identical in both directions, and none reaches the client before Identified") {
    withStack { stack =>
      Using.resource(identifiedClient(stack = stack)) { client =>
        val open = stack.agent.nextOpenSession()
        (open.rpcVersion, open.eventSubscriptions) shouldBe (1, Some(33))
        val data = stack.agent.openData(sessionId = open.sessionId)
        data.send(frame = EarlyEvent)
        client.isQuietFor(millis = 200) shouldBe true
        stack.agent.send(message = AgentMessage.SessionReady(sessionId = open.sessionId, negotiatedRpcVersion = 1))
        client.nextText() shouldBe identified
        client.nextText() shouldBe EarlyEvent
        client.sendText(Request)
        data.nextText() shouldBe Request
        data.send(frame = Response)
        client.nextText() shouldBe Response
      }
    }
  }

  test("an Identify without eventSubscriptions opens a session without them (SPEC 4.3 rule 4)") {
    withStack { stack =>
      Using.resource(identifiedClient(stack = stack, extra = "")) { _ =>
        stack.agent.nextOpenSession().eventSubscriptions shouldBe None
      }
    }
  }

  test("an unknown session id is refused before the upgrade") {
    withStack { stack =>
      dataStatus(stack = stack, headers = asAgent(sessionId = SessionId.generate(random = SecureRandom()))) shouldBe 404
    }
  }

  test("an already used session id is refused before the upgrade") {
    withStack { stack =>
      Using.resource(identifiedClient(stack = stack)) { _ =>
        val open = stack.agent.nextOpenSession()
        val _    = stack.agent.openData(sessionId = open.sessionId)
        dataStatus(stack = stack, headers = asAgent(sessionId = open.sessionId)) shouldBe 404
      }
    }
  }

  test("a session id that was cancelled is refused before the upgrade") {
    withStack { stack =>
      Using.resource(identifiedClient(stack = stack)) { _ =>
        val open = stack.agent.nextOpenSession()
        stack.agent.send(message =
          AgentMessage.SessionFailed(sessionId = open.sessionId, reason = SessionFailure.Timeout)
        )
        stack.agent.nextMessage() shouldBe RelayMessage.CancelSession(sessionId = open.sessionId)
        dataStatus(stack = stack, headers = asAgent(sessionId = open.sessionId)) shouldBe 404
      }
    }
  }

  test("a missing, repeated or malformed session header is refused with 400") {
    withStack { stack =>
      Seq(
        Seq(ClientCert -> AgentText),
        Seq(ClientCert -> AgentText, Session -> "0" * 32, Session -> "1" * 32),
        Seq(ClientCert -> AgentText, Session -> "not-a-session-id"),
        Seq(ClientCert -> AgentText, Session -> ("A" * 32)),
      ).map(headers => dataStatus(stack = stack, headers = headers)) shouldBe Seq(400, 400, 400, 400)
    }
  }

  test("a caller without the agent's fingerprint is refused with 403 and leaves the waiting session unclaimed") {
    withStack { stack =>
      Using.resource(identifiedClient(stack = stack)) { _ =>
        val open = stack.agent.nextOpenSession()
        Seq(
          Seq(Session    -> open.sessionId.text),
          Seq(ClientCert -> LaptopText, Session -> open.sessionId.text),
        ).map(headers => dataStatus(stack = stack, headers = headers)) shouldBe Seq(403, 403)
        dataStatus(stack = stack, headers = asAgent(sessionId = open.sessionId)) shouldBe 101
      }
    }
  }

  test("without SessionReady inside the budget the client is closed with 1011 and the agent hears CancelSession") {
    withStack(yaml = LoopbackYaml.replace("session_open_timeout_ms: 2000", "session_open_timeout_ms: 300")) { stack =>
      Using.resource(identifiedClient(stack = stack)) { client =>
        val open = stack.agent.nextOpenSession()
        val data = stack.agent.openData(sessionId = open.sessionId)
        client.awaitClose() shouldBe unavailable
        stack.agent.nextMessage() shouldBe RelayMessage.CancelSession(sessionId = open.sessionId)
        data.awaitClose() shouldBe Closed(code = 1000, reason = "the session was cancelled")
      }
    }
  }

  test("SessionFailed closes the client with 1011 and the agent hears CancelSession") {
    withStack { stack =>
      Using.resource(identifiedClient(stack = stack)) { client =>
        val open = stack.agent.nextOpenSession()
        stack.agent.send(message =
          AgentMessage.SessionFailed(sessionId = open.sessionId, reason = SessionFailure.ObsAuthFailed)
        )
        client.awaitClose() shouldBe unavailable
        stack.agent.nextMessage() shouldBe RelayMessage.CancelSession(sessionId = open.sessionId)
      }
    }
  }

  /** A client and a data channel of one paired session, with Identified already read. */
  private def withPaired[A](stack: Stack)(body: (RawClient, ScriptedData) => A): A =
    Using.resource(identifiedClient(stack = stack)) { client =>
      val open = stack.agent.nextOpenSession()
      val data = stack.agent.openData(sessionId = open.sessionId)
      stack.agent.send(message = AgentMessage.SessionReady(sessionId = open.sessionId, negotiatedRpcVersion = 1))
      client.nextText() shouldBe identified
      body(client, data)
    }

  test("a client that leaves closes its data channel") {
    withStack { stack =>
      withPaired(stack = stack) { (client, data) =>
        client.close()
        data.awaitClose() shouldBe Closed(code = 1000, reason = "the client left")
      }
    }
  }

  /** A paired client, its data channel and the session id `SessionEnded` names. */
  private def paired(stack: Stack): (RawClient, ScriptedData, SessionId) =
    val client = identifiedClient(stack = stack)
    val open   = stack.agent.nextOpenSession()
    val data   = stack.agent.openData(sessionId = open.sessionId)
    stack.agent.send(message = AgentMessage.SessionReady(sessionId = open.sessionId, negotiatedRpcVersion = 1))
    client.nextText() shouldBe identified
    (client, data, open.sessionId)

  test("SessionEnded before the client is told ready closes the client with 4008") {
    withStack { stack =>
      Using.resource(identifiedClient(stack = stack)) { client =>
        val open = stack.agent.nextOpenSession()
        val data = stack.agent.openData(sessionId = open.sessionId)
        stack.agent.send(message =
          AgentMessage.SessionEnded(sessionId = open.sessionId, code = Some(4008), reason = "already identified")
        )
        stack.agent.send(message = AgentMessage.SessionReady(sessionId = open.sessionId, negotiatedRpcVersion = 1))
        client.nextText() shouldBe identified
        data.close(code = 1001, reason = "going away")
        client.awaitClose() shouldBe Closed(code = 4008, reason = "already identified")
      }
    }
  }

  test("SessionEnded closes the client with OBS's close code, including 4008") {
    withStack { stack =>
      val (client, data, sessionId) = paired(stack = stack)
      Using.resource(client) { _ =>
        stack.agent.send(message =
          AgentMessage.SessionEnded(sessionId = sessionId, code = Some(4008), reason = "already identified")
        )
        data.close(code = 1001, reason = "going away")
        client.awaitClose() shouldBe Closed(code = 4008, reason = "already identified")
      }
    }
  }

  test("SessionEnded still chooses the client's close code when the data channel has already closed") {
    withStack { stack =>
      val (client, data, sessionId) = paired(stack = stack)
      Using.resource(client) { _ =>
        data.close(code          = 1001, reason = "going away")
        stack.agent.send(message =
          AgentMessage.SessionEnded(sessionId = sessionId, code = Some(4008), reason = "already identified")
        )
        client.awaitClose() shouldBe Closed(code = 4008, reason = "already identified")
      }
    }
  }

  test("SessionEnded without a close code closes the client with 1012") {
    withStack { stack =>
      val (client, _, sessionId) = paired(stack = stack)
      Using.resource(client) { _ =>
        stack.agent.send(message = AgentMessage.SessionEnded(sessionId = sessionId, code = None, reason = ""))
        client.awaitClose() shouldBe Closed(code = 1012, reason = "the OBS connection was lost")
      }
    }
  }

  test("a data channel that closes without SessionEnded closes its client with 1012") {
    withStack { stack =>
      val (client, data, _) = paired(stack = stack)
      Using.resource(client) { _ =>
        data.close(code = 4012, reason = "OBS closed")
        client.awaitClose() shouldBe Closed(code = 1012, reason = "the OBS connection was lost")
      }
    }
  }

  test("a binary frame on the data channel closes the client with 1011, not 1003") {
    withStack { stack =>
      val (client, data, _) = paired(stack = stack)
      Using.resource(client) { _ =>
        data.sendBinary(bytes = Array[Byte](1, 2, 3))
        client.awaitClose() shouldBe Closed(code = 1011, reason = "the session failed")
      }
    }
  }

  test("losing the control channel closes every session with 1012") {
    withStack { stack =>
      val waiting = RawUpgrade.open(port = stack.plainPort, path = TunnelProtocol.Routes.Client, headers = Seq.empty)
      waiting.nextText(): Unit
      val (client, data, _) = paired(stack = stack)
      Using.resource(client) { _ =>
        Using.resource(waiting) { _ =>
          stack.agent.close()
          val lost = Closed(code = 1012, reason = "the agent's control channel closed")
          client.awaitClose() shouldBe lost
          waiting.awaitClose() shouldBe lost
          // A raw socket does not answer the close frame, so the relay's read loop ends only once it is closed.
          client.close()
          waiting.close()
          data.awaitClose().code shouldBe 1000
        }
      }
    }
  }
