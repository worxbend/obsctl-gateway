package com.worxbend.obsctl.agent.application

import com.worxbend.obsctl.agent.{AgentTestDesign, Closed, LoopbackGatewayDialer, ScriptedDataChannel, ScriptedRelay}
import com.worxbend.obsctl.agent.AgentConfigFixture.{fingerprint, AgentText, GatewayText, ObsPassword}
import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, Limits, RelayMessage, SessionId}
import com.worxbend.obsctl.testkit.{FakeObsServer, FakeObsSettings}
import java.security.SecureRandom
import scala.annotation.tailrec
import scala.util.Using
import wvlet.uni.test.*

/** The agent's heartbeat: it notices a relay that stops answering, and it stays up while acks arrive (SPEC 4.3 rule 7). */
class RelayHeartbeatTest extends UniTest:
  private val IntervalMillis = 200
  private val FourIntervals  = 4L * IntervalMillis

  private val limits =
    Limits(pingIntervalMs = IntervalMillis, sessionOpenTimeoutMs = 2000, maxMessageBytes = 4194304)

  private def millisSince(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000L

  /** Acks heartbeats until the data channel is up, so opening OBS does not itself look like a lost relay. */
  @tailrec
  private def awaitData(relay: ScriptedRelay, deadlineNanos: Long): ScriptedDataChannel =
    if System.nanoTime() > deadlineNanos then throw AssertionError("the data channel did not open")
    else if relay.hasNoNewDataChannel then
      relay.nextMessage() match
        case AgentMessage.Heartbeat =>
          relay.send(message = RelayMessage.HeartbeatAck)
          awaitData(relay    = relay, deadlineNanos = deadlineNanos)
        case _: AgentMessage.SessionReady     => awaitData(relay = relay, deadlineNanos = deadlineNanos)
        case _: AgentMessage.ObsStatusChanged => awaitData(relay = relay, deadlineNanos = deadlineNanos)
        case _: AgentMessage.SessionFailed    => throw AssertionError("the session failed to open")
        case _: AgentMessage.TrustAck         => awaitData(relay = relay, deadlineNanos = deadlineNanos)
        case other                            => throw AssertionError(s"expected the data channel, got $other")
    else relay.nextDataChannel()

  private def failIfLate(elapsed: Long): Unit =
    if elapsed >= FourIntervals then fail(s"the relay was noticed after $elapsed ms; limit is $FourIntervals ms")
    if elapsed < IntervalMillis * 2L then fail(s"the relay was noticed after $elapsed ms, before two intervals")

  test("Heartbeats continue past four intervals while the relay answers HeartbeatAck") {
    Using.resource(ScriptedRelay.start()) { relay =>
      val gateway = LoopbackGatewayDialer(port = relay.port, certificate = AgentText)
      AgentTestDesign.of(obsUrl = "ws://127.0.0.1:1", gateway = gateway).run { (control: RelayControl) =>
        control.connect().fold(unreachable => fail(unreachable.detail), _ => ()): Unit
        relay.nextMessage() shouldMatch { case _: AgentMessage.AgentHello => }
        relay.send(message = RelayMessage.Welcome(limits = limits, gatewayCertificates = Set.empty))
        relay.nextMessage() shouldBe AgentMessage.TrustAck(gatewayCertificates = Set(fingerprint(text = GatewayText)))
        val deadline = System.nanoTime() + (FourIntervals + IntervalMillis) * 1_000_000L
        while System.nanoTime() < deadline do
          relay.nextMessage() shouldBe AgentMessage.Heartbeat
          relay.send(message = RelayMessage.HeartbeatAck)
      }
    }
  }

  test("three intervals without HeartbeatAck closes the control channel and open data channels") {
    Using.resource(FakeObsServer.start(settings = FakeObsSettings.withPassword(password = Sensitive(ObsPassword)))) {
      fake =>
        Using.resource(ScriptedRelay.start()) { relay =>
          val gateway = LoopbackGatewayDialer(port = relay.port, certificate = AgentText)
          AgentTestDesign.of(obsUrl = fake.url, gateway = gateway).run { (control: RelayControl) =>
            control.connect().fold(unreachable => fail(unreachable.detail), _ => ()): Unit
            relay.nextMessage() shouldMatch { case _: AgentMessage.AgentHello => }
            relay.send(message = RelayMessage.Welcome(limits = limits, gatewayCertificates = Set.empty))
            relay.nextMessage() shouldBe
              AgentMessage.TrustAck(gatewayCertificates = Set(fingerprint(text = GatewayText)))
            val sessionId = SessionId.generate(random = SecureRandom())
            relay.send(message =
              RelayMessage.OpenSession(sessionId = sessionId, rpcVersion = 1, eventSubscriptions = Some(65615L))
            )
            val data    = awaitData(relay = relay, deadlineNanos = System.nanoTime() + 5_000_000_000L)
            val started = System.nanoTime()
            val closed  = relay.awaitClose()
            failIfLate(elapsed = millisSince(startNanos = started))
            closed shouldBe Closed(code = 1001, reason = "no heartbeat from the relay")
            data.awaitClose().code shouldBe 1001
          }
        }
    }
  }
