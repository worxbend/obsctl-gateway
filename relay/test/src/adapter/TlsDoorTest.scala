package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, Hello, Identified, IdentifyFixture, ObsAuthentication}
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, ObsStatus, TunnelProtocol}
import com.worxbend.obsctl.relay.RelayConfigFixture.{
  digest,
  load,
  AgentText,
  GatewayText,
  LaptopText,
  LoopbackYaml,
  Password,
}
import com.worxbend.obsctl.relay.domain.{AgentPresence, AgentStatus, IdentifiedClient, SessionOpener}
import com.worxbend.obsctl.relay.{RecordingOpener, RelayDesign}
import scala.util.Using
import wvlet.uni.design.Design
import wvlet.uni.test.*

/** The client route on the TLS-side listener, and a plain listener that stays closed when switched off (SPEC 4.2
  * rules 1–2, 4.4, S11 without the edge).
  */
class TlsDoorTest extends UniTest:
  private val Client     = TunnelProtocol.Routes.Client
  private val ClientCert = TunnelProtocol.Headers.ClientCert

  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )

  final private case class Relay(ports: ListenerPorts, presence: AgentPresence, opener: RecordingOpener)

  private def withRelay[A](yaml: String)(body: Relay => A): A =
    val opener = RecordingOpener()
    (RelayDesign.of(config = load(yaml = yaml)) + Design.newDesign.bindInstance[SessionOpener](opener))
      .withSession { session =>
        val ports = session.build[RelayListeners].ports.getOrElse(throw AssertionError("the listeners did not start"))
        body(Relay(ports = ports, presence = session.build[AgentPresence], opener = opener))
      }

  private def withAgent[A](relay: Relay, obs: ObsStatus)(body: => A): A =
    val agent = ScriptedAgent.connect(port = relay.ports.tls, certificate = AgentText)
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

  /** The obsctl fixture, authenticated for the live challenge, through to Identified. */
  private def openSession(port: Int, certificate: String, relay: Relay): Unit =
    val fixture = IdentifyFixture.all.filterNot(_.isParserOnly).head
    Using.resource(
      RawUpgrade.open(port = port, path = Client, headers = Seq(ClientCert -> certificate))
    ) { client =>
      client.status shouldBe 101
      client.sendText(fixture.frame(authentication = respond(hello = readHello(client = client))))
      val opened = relay.opener.nextOpened()
      opened.client shouldBe IdentifiedClient(rpcVersion = 1, eventSubscriptions = Some(fixture.eventSubscriptions))
      opened.session.ready(negotiatedRpcVersion = 1)
      HandshakeCodec.decodeIdentified(text = client.nextText()) shouldBe
        Right(Identified(negotiatedRpcVersion = 1))
    }

  test("a registered fingerprint with the right password gets a session on the TLS door") {
    withRelay(yaml = LoopbackYaml) { relay =>
      withAgent(relay = relay, obs = obsUp) {
        openSession(port = relay.ports.tls, certificate = LaptopText, relay = relay)
      }
    }
  }

  test("a missing or unregistered fingerprint on the TLS door gets 403") {
    val refused = Seq(
      "missing"           -> Seq.empty,
      "unregistered"      -> Seq(ClientCert -> digest(start = "dead")),
      "the relay's own"   -> Seq(ClientCert -> GatewayText),
      "upper case"        -> Seq(ClientCert -> LaptopText.toUpperCase),
      "duplicated"        -> Seq(ClientCert -> LaptopText, ClientCert -> LaptopText),
      "malformed"         -> Seq(ClientCert -> "sha256:b21e"),
      "empty"             -> Seq(ClientCert -> ""),
      "wrong header name" -> Seq("X-Obsctl-Client-Certificate" -> LaptopText),
    )
    withRelay(yaml = LoopbackYaml) { relay =>
      withAgent(relay = relay, obs = obsUp) {
        val statuses = refused.map((name, headers) =>
          name -> RawUpgrade.status(port = relay.ports.tls, path = Client, headers = headers)
        )
        statuses shouldBe refused.map((name, _) => name -> 403)
        relay.opener.hasOpened shouldBe false
      }
    }
  }

  test("the agent's fingerprint cannot open a client session") {
    withRelay(yaml = LoopbackYaml) { relay =>
      withAgent(relay = relay, obs = obsUp) {
        RawUpgrade.status(port = relay.ports.tls, path = Client, headers = Seq(ClientCert -> AgentText)) shouldBe 403
        relay.opener.hasOpened shouldBe false
      }
    }
  }

  test("with the plain door off its listener is closed while the TLS door works") {
    withRelay(yaml = LoopbackYaml.replace("enabled: true", "enabled: false")) { relay =>
      relay.ports.plain shouldBe None
      withAgent(relay = relay, obs = obsUp) {
        openSession(port = relay.ports.tls, certificate = LaptopText, relay = relay)
      }
    }
  }

  test("a registered fingerprint with a wrong password on the TLS door is closed with 4009 and opens no session") {
    withRelay(yaml = LoopbackYaml) { relay =>
      withAgent(relay = relay, obs = obsUp) {
        Using.resource(
          RawUpgrade.open(port = relay.ports.tls, path = Client, headers = Seq(ClientCert -> LaptopText))
        ) { client =>
          client.status shouldBe 101
          val _ = readHello(client = client)
          client.sendText("""{"op":1,"d":{"rpcVersion":1,"authentication":"wrong"}}""")
          client.awaitClose() shouldBe Closed(code = 4009, reason = "authentication failed")
        }
        relay.opener.hasOpened shouldBe false
      }
    }
  }

  test("the TLS door answers 503 when the agent is offline, even with a registered client fingerprint") {
    withRelay(yaml = LoopbackYaml) { relay =>
      RawUpgrade.status(port = relay.ports.tls, path = Client, headers = Seq(ClientCert -> LaptopText)) shouldBe 503
      relay.opener.hasOpened shouldBe false
    }
  }

  test("the plain door ignores the certificate header") {
    withRelay(yaml = LoopbackYaml) { relay =>
      val plain = relay.ports.plain.getOrElse(throw AssertionError("the plain listener did not start"))
      withAgent(relay = relay, obs = obsUp) {
        Seq(
          Seq.empty[(String, String)],
          Seq(ClientCert -> AgentText),
          Seq(ClientCert -> digest(start = "dead")),
        ) foreach { headers =>
          RawUpgrade.status(port = plain, path = Client, headers = headers) shouldBe 101
        }
      }
    }
  }
