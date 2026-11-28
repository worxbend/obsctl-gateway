package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, Limits, ObsStatus, RelayMessage, TunnelProtocol}
import com.worxbend.obsctl.relay.RelayConfigFixture.{fingerprint, load, ExampleYaml, GatewayText}
import com.worxbend.obsctl.relay.adapter.FixedRelayConfigSource
import com.worxbend.obsctl.relay.domain.{AgentStatus, ControlChannel}
import scala.collection.mutable.ArrayBuffer
import wvlet.uni.test.*

class AgentControlTest extends UniTest:
  final private case class Closed(code: Int, reason: String)

  final private class FakeChannel extends ControlChannel:
    val sent: ArrayBuffer[RelayMessage] = ArrayBuffer.empty
    val closes: ArrayBuffer[Closed]     = ArrayBuffer.empty

    def send(message: RelayMessage): Unit = sent += message

    def close(code: Int, reason: String): Unit = closes += Closed(code = code, reason = reason)

  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )
  private val obsDown =
    ObsStatus(reachable = false, obsStudioVersion = None, obsWebSocketVersion = None, rpcVersion = None)

  private val protocolError = Closed(code = 1002, reason = "protocol error")

  private def newControl(): AgentControl =
    AgentControl(configuration = FixedRelayConfigSource(load(yaml = ExampleYaml)))

  private def hello(obs: ObsStatus): String =
    AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = "0.1.0", obs = obs).toJson

  test("the agent is offline while no control channel is open") {
    newControl().status shouldBe AgentStatus.Offline
  }

  test("an open channel is offline until AgentHello, then online with its OBS status and answered by Welcome") {
    val control = newControl()
    val channel = FakeChannel()
    control.opened(channel = channel)
    control.status shouldBe AgentStatus.Offline
    control.received(channel = channel, text = hello(obs = obsUp))
    control.status shouldBe AgentStatus.Online(obs = obsUp)
    channel.sent.toSeq shouldBe Seq(
      RelayMessage.Welcome(
        limits              = Limits(pingIntervalMs = 5000, sessionOpenTimeoutMs = 2000, maxMessageBytes = 4194304),
        gatewayCertificates = Set(fingerprint(GatewayText)),
      )
    )
  }

  test("ObsStatusChanged replaces the OBS status") {
    val control   = newControl()
    val channel   = FakeChannel()
    control.opened(channel   = channel)
    control.received(channel = channel, text = hello(obs = obsUp))
    control.received(channel = channel, text = AgentMessage.ObsStatusChanged(obs = obsDown).toJson)
    control.status shouldBe AgentStatus.Online(obs = obsDown)
  }

  test("a second channel replaces the first, which is closed and then ignored") {
    val control   = newControl()
    val first     = FakeChannel()
    val second    = FakeChannel()
    control.opened(channel   = first)
    control.received(channel = first, text = hello(obs = obsUp))
    control.opened(channel   = second)
    first.closes.toSeq shouldBe Seq(Closed(code = 1000, reason = "replaced by a newer control channel"))
    control.status shouldBe AgentStatus.Offline
    control.received(channel = second, text = hello(obs = obsDown))
    control.received(channel = first, text  = AgentMessage.ObsStatusChanged(obs = obsUp).toJson)
    control.closed(channel   = first)
    control.status shouldBe AgentStatus.Online(obs = obsDown)
    second.closes shouldBe empty
  }

  test("the agent goes offline when its channel closes") {
    val control   = newControl()
    val channel   = FakeChannel()
    control.opened(channel   = channel)
    control.received(channel = channel, text = hello(obs = obsUp))
    control.closed(channel   = channel)
    control.status shouldBe AgentStatus.Offline
  }

  test("a message before AgentHello closes the channel with a protocol error") {
    val control   = newControl()
    val channel   = FakeChannel()
    control.opened(channel   = channel)
    control.received(channel = channel, text = AgentMessage.ObsStatusChanged(obs = obsUp).toJson)
    channel.closes.toSeq shouldBe Seq(protocolError)
    channel.sent shouldBe empty
    control.status shouldBe AgentStatus.Offline
  }

  test("an AgentHello of another protocol version closes the channel with a protocol error") {
    val control = newControl()
    val channel = FakeChannel()
    control.opened(channel = channel)
    control.received(
      channel = channel,
      text    = AgentMessage.AgentHello(protocolVersion = 2, agentVersion = "9.0.0", obs = obsUp).toJson,
    )
    channel.closes.toSeq shouldBe Seq(protocolError)
    control.status shouldBe AgentStatus.Offline
  }

  test("an unreadable or binary message closes the channel, and the agent is offline at once") {
    Seq[(AgentControl, ControlChannel) => Unit](
      (control, channel) => control.received(channel = channel, text = "{\"@type\":\"Nonsense\"}"),
      (control, channel) => control.received(channel = channel, text = "not json"),
      (control, channel) => control.receivedBinary(channel = channel),
    ) foreach { receive =>
      val control   = newControl()
      val channel   = FakeChannel()
      control.opened(channel   = channel)
      control.received(channel = channel, text = hello(obs = obsUp))
      receive(control, channel)
      channel.closes.toSeq shouldBe Seq(protocolError)
      control.status shouldBe AgentStatus.Offline
    }
  }

  test("messages handled by later tasks are accepted without effect") {
    val control   = newControl()
    val channel   = FakeChannel()
    control.opened(channel   = channel)
    control.received(channel = channel, text = hello(obs = obsUp))
    control.received(channel = channel, text = AgentMessage.Heartbeat.toJson)
    channel.closes shouldBe empty
    control.status shouldBe AgentStatus.Online(obs = obsUp)
  }
