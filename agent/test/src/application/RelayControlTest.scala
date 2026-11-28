package com.worxbend.obsctl.agent.application

import com.worxbend.obsctl.agent.{AgentDesign, Closed, LoopbackGatewayDialer, ScriptedRelay}
import com.worxbend.obsctl.agent.AgentConfigFixture.{config, fingerprint, AgentText, GatewayText, ObsPassword}
import com.worxbend.obsctl.agent.domain.{AgentRelease, GatewayUnreachable}
import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, Limits, ObsStatus, RelayMessage, TunnelProtocol}
import com.worxbend.obsctl.testkit.{FakeObsServer, FakeObsSettings}
import java.net.ServerSocket
import scala.util.Using
import wvlet.uni.test.*

class RelayControlTest extends UniTest:
  private val limits = Limits(pingIntervalMs = 5000, sessionOpenTimeoutMs = 2000, maxMessageBytes = 4194304)
  private val obsUp  = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.1.2"),
    obsWebSocketVersion = Some("5.6.3"),
    rpcVersion          = Some(1),
  )
  private val obsDown =
    ObsStatus(reachable = false, obsStudioVersion = None, obsWebSocketVersion = None, rpcVersion = None)

  /** A port nothing listens on. */
  private def closedPort(): Int = Using.resource(ServerSocket(0))(_.getLocalPort)

  private def withFakeObs[A](body: String => A): A =
    Using.resource(FakeObsServer.start(settings = FakeObsSettings.withPassword(password = Sensitive(ObsPassword)))) {
      fake => body(fake.url)
    }

  /** The agent's design with OBS at `obsUrl`, dialing the relay at `relayPort`. */
  private def withControl[A](obsUrl: String, relayPort: Int)(body: RelayControl => A): A =
    val dialer = LoopbackGatewayDialer(port = relayPort, certificate = AgentText)
    AgentDesign.of(config = config(obsUrl = obsUrl), gateway = dialer).run((control: RelayControl) => body(control))

  /** Connects the agent to a fresh scripted relay with OBS at `obsUrl`, and hands both on. */
  private def withConnected[A](obsUrl: String)(body: (ScriptedRelay, RelayControl) => A): A =
    Using.resource(ScriptedRelay.start()) { relay =>
      withControl(obsUrl = obsUrl, relayPort = relay.port) { control =>
        control.connect().fold(unreachable => fail(unreachable.detail), _ => body(relay, control))
      }
    }

  private def eventually(condition: => Boolean): Boolean =
    val deadline = System.nanoTime() + 5_000_000_000L
    while !condition && System.nanoTime() < deadline do Thread.sleep(10)
    condition

  test("against a scripted relay and FakeObsServer, AgentHello carries the real OBS versions") {
    withFakeObs { obsUrl =>
      withConnected(obsUrl = obsUrl) { (relay, _) =>
        relay.nextMessage() shouldBe AgentMessage.AgentHello(
          protocolVersion = TunnelProtocol.Version,
          agentVersion    = AgentRelease.Version,
          obs             = obsUp,
        )
        relay.certificateHeader shouldBe Some(AgentText)
      }
    }
  }

  test("with OBS down, AgentHello says unreachable") {
    withConnected(obsUrl = s"ws://127.0.0.1:${closedPort()}") { (relay, _) =>
      relay.nextMessage() shouldBe AgentMessage.AgentHello(
        protocolVersion = TunnelProtocol.Version,
        agentVersion    = AgentRelease.Version,
        obs             = obsDown,
      )
    }
  }

  test("connect returns what the probe saw of OBS") {
    withFakeObs { obsUrl =>
      Using.resource(ScriptedRelay.start()) { relay =>
        withControl(obsUrl = obsUrl, relayPort = relay.port)(_.connect()) shouldBe Right(obsUp)
      }
    }
  }

  test("the agent keeps the limits of the relay's Welcome") {
    withConnected(obsUrl = s"ws://127.0.0.1:${closedPort()}") { (relay, control) =>
      relay.nextMessage(): Unit
      control.limits shouldBe None
      relay.send(message = RelayMessage.Welcome(limits = limits, gatewayCertificates = Set(fingerprint(GatewayText))))
      eventually(control.limits.contains(limits)) shouldBe true
    }
  }

  test("a control frame the agent cannot read closes the channel with 1008") {
    val unreadable = Seq(
      "not json",
      "[]",
      """{"@type":"Promote"}""",
      """{"@type":"Welcome","limits":{"pingIntervalMs":0,"sessionOpenTimeoutMs":1,"maxMessageBytes":1},""" +
        """"gatewayCertificates":[]}""",
    )
    unreadable foreach { text =>
      withConnected(obsUrl = s"ws://127.0.0.1:${closedPort()}") { (relay, control) =>
        relay.nextMessage(): Unit
        relay.sendText(text = text)
        relay.awaitClose() shouldBe Closed(code = 1008, reason = "protocol error")
        control.limits shouldBe None
      }
    }
  }

  test("a binary control frame closes the channel with 1008") {
    withConnected(obsUrl = s"ws://127.0.0.1:${closedPort()}") { (relay, _) =>
      relay.nextMessage(): Unit
      relay.sendBinary(bytes = Array[Byte](1, 2, 3))
      relay.awaitClose().code shouldBe 1008
    }
  }

  test("a relay that cannot be reached is reported as unreachable, not thrown") {
    withControl(obsUrl = s"ws://127.0.0.1:${closedPort()}", relayPort = closedPort())(_.connect()) match
      case Left(GatewayUnreachable(detail)) => detail.nonEmpty shouldBe true
      case other                            => fail(s"expected the relay to be unreachable, got $other")
  }

  test("shutting the design down closes the control channel with 1001") {
    Using.resource(ScriptedRelay.start()) { relay =>
      withControl(obsUrl = s"ws://127.0.0.1:${closedPort()}", relayPort = relay.port)(_.connect()): Unit
      relay.awaitClose() shouldBe Closed(code = 1001, reason = "agent stopping")
    }
  }
