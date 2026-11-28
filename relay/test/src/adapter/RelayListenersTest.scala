package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, Limits, ObsStatus, RelayMessage, TunnelProtocol}
import com.worxbend.obsctl.relay.RelayConfigFixture.{
  digest,
  fingerprint,
  load,
  AgentText,
  GatewayText,
  LaptopText,
  LoopbackYaml,
}
import com.worxbend.obsctl.relay.RelayDesign
import com.worxbend.obsctl.relay.domain.{AgentPresence, AgentStatus}
import java.net.{ConnectException, Socket}
import wvlet.uni.test.*

class RelayListenersTest extends UniTest:
  private val ClientCert = TunnelProtocol.Headers.ClientCert
  private val Control    = TunnelProtocol.Routes.Control

  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )
  private val obsDown =
    ObsStatus(reachable = false, obsStudioVersion = None, obsWebSocketVersion = None, rpcVersion = None)

  private def withRelay[A](yaml: String)(body: (ListenerPorts, AgentPresence) => A): A =
    RelayDesign.of(config = load(yaml = yaml)).withSession { session =>
      val listeners = session.build[RelayListeners]
      body(listeners.ports.getOrElse(throw AssertionError("the listeners did not start")), session.build[AgentPresence])
    }

  private def hello(obs: ObsStatus): AgentMessage =
    AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = "0.1.0", obs = obs)

  /** Presence changes on the relay's socket threads, after the client side has seen its own event. */
  private def eventually(presence: AgentPresence, expected: AgentStatus): Unit =
    val deadline = System.nanoTime() + 5_000_000_000L
    while presence.status != expected && System.nanoTime() < deadline do Thread.sleep(10)
    presence.status shouldBe expected

  test("the agent fingerprint is accepted; AgentHello is answered by Welcome and the agent is online") {
    withRelay(yaml = LoopbackYaml) { (ports, presence) =>
      val agent = ScriptedAgent.connect(port = ports.tls, certificate = AgentText)
      agent.send(message = hello(obs = obsUp))
      agent.nextMessage() shouldBe RelayMessage.Welcome(
        limits              = Limits(pingIntervalMs = 5000, sessionOpenTimeoutMs = 2000, maxMessageBytes = 4194304),
        gatewayCertificates = Set(fingerprint(GatewayText)),
      )
      eventually(presence = presence, expected = AgentStatus.Online(obs = obsUp))
      agent.close()
    }
  }

  test("a missing, malformed, duplicated or different fingerprint header is refused with 403 before the upgrade") {
    val paired  = "sha256:" + AgentText.drop("sha256:".length).grouped(2).mkString(":")
    val refused = Seq(
      "missing"           -> Seq.empty,
      "malformed"         -> Seq(ClientCert -> "sha256:77c1"),
      "upper case"        -> Seq(ClientCert -> AgentText.toUpperCase),
      "paired"            -> Seq(ClientCert -> paired),
      "empty"             -> Seq(ClientCert -> ""),
      "duplicated"        -> Seq(ClientCert -> AgentText, ClientCert -> AgentText),
      "joined in one"     -> Seq(ClientCert -> s"$AgentText, $AgentText"),
      "agent and client"  -> Seq(ClientCert -> AgentText, ClientCert -> LaptopText),
      "a client's"        -> Seq(ClientCert -> LaptopText),
      "the relay's own"   -> Seq(ClientCert -> GatewayText),
      "unregistered"      -> Seq(ClientCert -> digest(start = "dead")),
      "wrong header name" -> Seq("X-Obsctl-Client-Certificate" -> AgentText),
    )
    withRelay(yaml = LoopbackYaml) { (ports, presence) =>
      val statuses = refused.map((name, headers) => name -> RawUpgrade.status(ports.tls, Control, headers))
      statuses shouldBe refused.map((name, _) => name -> 403)
      presence.status shouldBe AgentStatus.Offline
    }
  }

  test("the header name matches regardless of case, as HTTP header names do") {
    withRelay(yaml = LoopbackYaml) { (ports, _) =>
      RawUpgrade.status(ports.tls, Control, Seq("x-obsctl-client-cert" -> AgentText)) shouldBe 101
    }
  }

  test("the plain listener has no agent route") {
    withRelay(yaml = LoopbackYaml) { (ports, _) =>
      val plain = ports.plain.getOrElse(throw AssertionError("the plain listener did not start"))
      Seq(Control, TunnelProtocol.Routes.Data).map(path =>
        RawUpgrade.status(plain, path, Seq(ClientCert -> AgentText))
      ) shouldBe
        Seq(404, 404)
    }
  }

  test("a listener bound to 127.0.0.1 accepts the public IP address the edge passes on as Host") {
    withRelay(yaml = LoopbackYaml) { (ports, _) =>
      RawUpgrade.status(
        port    = ports.tls,
        path    = Control,
        host    = "203.0.113.10:443",
        headers = Seq(ClientCert -> AgentText),
      ) shouldBe 101
    }
  }

  test("a second control channel replaces the first, which is closed") {
    withRelay(yaml = LoopbackYaml) { (ports, presence) =>
      val first = ScriptedAgent.connect(port = ports.tls, certificate = AgentText)
      first.send(message = hello(obs = obsUp))
      first.nextMessage() shouldMatch { case _: RelayMessage.Welcome => }
      val second = ScriptedAgent.connect(port = ports.tls, certificate = AgentText)
      first.awaitClose() shouldBe Closed(code = 1000, reason = "replaced by a newer control channel")
      second.send(message = hello(obs = obsDown))
      second.nextMessage() shouldMatch { case _: RelayMessage.Welcome => }
      eventually(presence = presence, expected = AgentStatus.Online(obs = obsDown))
      second.close()
    }
  }

  test("presence goes offline on disconnect") {
    withRelay(yaml = LoopbackYaml) { (ports, presence) =>
      val agent  = ScriptedAgent.connect(port = ports.tls, certificate = AgentText)
      agent.send(message  = hello(obs = obsUp))
      eventually(presence = presence, expected = AgentStatus.Online(obs = obsUp))
      agent.close()
      eventually(presence = presence, expected = AgentStatus.Offline)
    }
  }

  test("an ObsStatusChanged on the channel reaches presence") {
    withRelay(yaml = LoopbackYaml) { (ports, presence) =>
      val agent  = ScriptedAgent.connect(port = ports.tls, certificate = AgentText)
      agent.send(message  = hello(obs = obsUp))
      agent.send(message  = AgentMessage.ObsStatusChanged(obs = obsDown))
      eventually(presence = presence, expected = AgentStatus.Online(obs = obsDown))
      agent.close()
    }
  }

  test("a message before AgentHello closes the channel with 1002") {
    withRelay(yaml = LoopbackYaml) { (ports, _) =>
      val agent = ScriptedAgent.connect(port = ports.tls, certificate = AgentText)
      agent.send(message = AgentMessage.Heartbeat)
      agent.awaitClose() shouldBe Closed(code = 1002, reason = "protocol error")
    }
  }

  test("a disabled plain listener is not started") {
    withRelay(yaml = LoopbackYaml.replace("enabled: true", "enabled: false")) { (ports, _) =>
      ports.plain shouldBe None
    }
  }

  test("shutting the design down stops both listeners, also with a control channel open") {
    val (ports, agent) = withRelay(yaml = LoopbackYaml) { (ports, presence) =>
      val agent  = ScriptedAgent.connect(port = ports.tls, certificate = AgentText)
      agent.send(message  = hello(obs = obsUp))
      eventually(presence = presence, expected = AgentStatus.Online(obs = obsUp))
      (ports, agent)
    }
    val _ = agent.awaitClose()
    (ports.tls +: ports.plain.toSeq) foreach { port =>
      intercept[ConnectException](Socket("127.0.0.1", port).close())
    }
  }
