package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, Hello, Identified, IdentifyFixture, ObsAuthentication}
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, ObsStatus, TunnelProtocol}
import com.worxbend.obsctl.relay.RelayConfigFixture.{load, AgentText, LoopbackYaml, Password}
import com.worxbend.obsctl.relay.domain.{AgentPresence, AgentStatus, IdentifiedClient, SessionOpener}
import com.worxbend.obsctl.relay.{RecordingOpener, RelayDesign}
import scala.util.Using
import wvlet.uni.design.Design
import wvlet.uni.test.*

class ClientRouteTest extends UniTest:
  private val Client      = TunnelProtocol.Routes.Client
  private val Subprotocol = "Sec-WebSocket-Protocol"

  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )

  final private case class Relay(plainPort: Int, tlsPort: Int, presence: AgentPresence, opener: RecordingOpener)

  private def withRelay[A](body: Relay => A): A =
    val opener = RecordingOpener()
    (RelayDesign.of(config = load(yaml = LoopbackYaml)) + Design.newDesign.bindInstance[SessionOpener](opener))
      .withSession { session =>
        val ports = session.build[RelayListeners].ports.getOrElse(throw AssertionError("the listeners did not start"))
        body(
          Relay(
            plainPort = ports.plain.getOrElse(throw AssertionError("the plain listener did not start")),
            tlsPort   = ports.tls,
            presence  = session.build[AgentPresence],
            opener    = opener,
          )
        )
      }

  /** Connects a scripted agent that reports `obs`, and waits until the relay counts it online. */
  private def withAgent[A](relay: Relay, obs: ObsStatus)(body: => A): A =
    val agent = ScriptedAgent.connect(port = relay.tlsPort, certificate = AgentText)
    try
      agent.send(message =
        AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = "0.1.0", obs = obs)
      )
      val deadline = System.nanoTime() + 5_000_000_000L
      while relay.presence.status != AgentStatus.Online(obs = obs) && System.nanoTime() < deadline do Thread.sleep(10)
      relay.presence.status shouldBe AgentStatus.Online(obs = obs)
      body
    finally agent.close()

  private def respond(hello: Hello): String =
    ObsAuthentication.respond(
      password   = Sensitive(Password),
      parameters = hello.authentication.getOrElse(throw AssertionError("the relay's Hello asks for no password")),
    )

  private def readHello(client: RawClient): Hello =
    HandshakeCodec.decodeHello(text = client.nextText()).fold(error => throw AssertionError(error.toString), identity)

  test("an upgrade while the agent is offline gets 503") {
    withRelay { relay =>
      RawUpgrade.status(relay.plainPort, Client, Seq.empty) shouldBe 503
    }
  }

  test("an upgrade while OBS is unreachable gets 503") {
    withRelay { relay =>
      val obsDown = ObsStatus(reachable = false, obsStudioVersion = None, obsWebSocketVersion = None, rpcVersion = None)
      withAgent(relay = relay, obs = obsDown) {
        RawUpgrade.status(relay.plainPort, Client, Seq.empty) shouldBe 503
      }
    }
  }

  test("a request for obswebsocket.msgpack gets 400") {
    withRelay { relay =>
      withAgent(relay = relay, obs = obsUp) {
        RawUpgrade.status(relay.plainPort, Client, Seq(Subprotocol -> "obswebsocket.msgpack")) shouldBe 400
      }
    }
  }

  test("no Sec-WebSocket-Protocol header is sent, whether or not the client asked for obswebsocket.json") {
    withRelay { relay =>
      withAgent(relay = relay, obs = obsUp) {
        Seq(Seq(Subprotocol -> "obswebsocket.json"), Seq.empty) foreach { headers =>
          Using.resource(RawUpgrade.open(port = relay.plainPort, path = Client, headers = headers)) { client =>
            client.status shouldBe 101
            client.hasHeader(Subprotocol) shouldBe false
          }
        }
      }
    }
  }

  test("Hello comes at once with the agent's OBS versions and a new challenge for every connection") {
    withRelay { relay =>
      withAgent(relay = relay, obs = obsUp) {
        val hellos = (1 to 2).map { _ =>
          Using.resource(RawUpgrade.open(port = relay.plainPort, path = Client, headers = Seq.empty))(readHello)
        }
        hellos.map(hello => (hello.obsStudioVersion, hello.obsWebSocketVersion, hello.rpcVersion)) shouldBe
          Seq.fill(2)(("31.0.2", "5.5.4", 1))
        hellos.flatMap(_.authentication).map(_.challenge.text).distinct.size shouldBe 2
      }
    }
  }

  test("each client fixture, with authentication for the live challenge, is accepted and identified") {
    withRelay { relay =>
      withAgent(relay = relay, obs = obsUp) {
        IdentifyFixture.all.filterNot(_.isParserOnly) foreach { fixture =>
          val headers = fixture.subprotocol.map(Subprotocol -> _).toSeq
          Using.resource(RawUpgrade.open(port = relay.plainPort, path = Client, headers = headers)) { client =>
            client.status shouldBe 101
            client.sendText(fixture.frame(authentication = respond(hello = readHello(client = client))))
            val opened = relay.opener.nextOpened()
            opened.client shouldBe
              IdentifiedClient(rpcVersion = 1, eventSubscriptions = Some(fixture.eventSubscriptions))
            opened.session.ready(negotiatedRpcVersion = 1)
            HandshakeCodec.decodeIdentified(text = client.nextText()) shouldBe
              Right(Identified(negotiatedRpcVersion = 1))
            client.sendText("""{"op":6,"d":{"requestType":"GetVersion","requestId":"1"}}""")
            opened.upstream.nextFrame() shouldBe """{"op":6,"d":{"requestType":"GetVersion","requestId":"1"}}"""
          }
        }
      }
    }
  }

  test("a wrong password is closed with 4009 and opens no session") {
    withRelay { relay =>
      withAgent(relay = relay, obs = obsUp) {
        Using.resource(RawUpgrade.open(port = relay.plainPort, path = Client, headers = Seq.empty)) { client =>
          val _ = readHello(client = client)
          client.sendText("""{"op":1,"d":{"rpcVersion":1,"authentication":"wrong"}}""")
          client.awaitClose() shouldBe Closed(code = 4009, reason = "authentication failed")
        }
        relay.opener.hasOpened shouldBe false
      }
    }
  }

  test("a client that leaves after Identify ends its upstream session") {
    withRelay { relay =>
      withAgent(relay = relay, obs = obsUp) {
        val client = RawUpgrade.open(port = relay.plainPort, path = Client, headers = Seq.empty)
        client.sendText(IdentifyFixture.all.head.frame(authentication = respond(hello = readHello(client = client))))
        val opened = relay.opener.nextOpened()
        client.close()
        opened.upstream.awaitClosed() shouldBe true
      }
    }
  }

  test("without T1.11 the design's own opener closes an identified client with 1011") {
    RelayDesign.of(config = load(yaml = LoopbackYaml)).withSession { session =>
      val ports = session.build[RelayListeners].ports.getOrElse(throw AssertionError("the listeners did not start"))
      val relay = Relay(
        plainPort = ports.plain.getOrElse(throw AssertionError("the plain listener did not start")),
        tlsPort   = ports.tls,
        presence  = session.build[AgentPresence],
        opener    = RecordingOpener(), // not bound: the design keeps its own opener
      )
      withAgent(relay = relay, obs = obsUp) {
        Using.resource(RawUpgrade.open(port = relay.plainPort, path = Client, headers = Seq.empty)) { client =>
          client.sendText(IdentifyFixture.all.head.frame(authentication = respond(hello = readHello(client = client))))
          client.awaitClose() shouldBe Closed(code = 1011, reason = "the OBS session could not be opened")
        }
      }
    }
  }
