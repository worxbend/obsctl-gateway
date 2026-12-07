package com.worxbend.obsctl.agent.application

import com.worxbend.obsctl.agent.{AgentTestDesign, Closed, LoopbackGatewayDialer, ScriptedRelay}
import com.worxbend.obsctl.agent.AgentConfigFixture.{fingerprint, AgentText, GatewayText, ObsPassword}
import com.worxbend.obsctl.agent.domain.{
  AgentRelease,
  GatewayDialer,
  GatewayFrameSink,
  GatewayLink,
  GatewayUnreachable,
  ObsConnector,
  ObsFrameSink,
  ObsPipe,
  ObsSessionRequest,
  ObsSight,
  RelayPins,
}
import com.worxbend.obsctl.kernel.{CertificateFingerprint, Sensitive}
import com.worxbend.obsctl.protocol.tunnel.{
  AgentMessage,
  Limits,
  ObsStatus,
  RelayMessage,
  SessionFailure,
  TunnelProtocol,
}
import com.worxbend.obsctl.testkit.{FakeObsServer, FakeObsSettings}
import java.net.ServerSocket
import java.time.{Clock, Duration}
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*
import scala.util.Using
import wvlet.uni.test.*

class RelayControlTest extends UniTest:
  private val limits = Limits(pingIntervalMs = 5000, sessionOpenTimeoutMs = 2000, maxMessageBytes = 4194304)

  /** Long enough that a heartbeat cannot arrive inside the status bound. */
  private val quietLimits = Limits(pingIntervalMs = 60000, sessionOpenTimeoutMs = 2000, maxMessageBytes = 4194304)

  private val StatusBoundMillis = 2000L
  private val obsUp             = ObsStatus(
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
    AgentTestDesign.of(obsUrl = obsUrl, gateway = dialer).run((control: RelayControl) => body(control))

  /** Connects the agent to a fresh scripted relay with OBS at `obsUrl`, and hands both on. */
  private def withConnected[A](obsUrl: String)(body: (ScriptedRelay, RelayControl) => A): A =
    Using.resource(ScriptedRelay.start()) { relay =>
      withControl(obsUrl = obsUrl, relayPort = relay.port) { control =>
        control.connect().fold(unreachable => fail(unreachable.detail), _ => body(relay, control))
      }
    }

  private def stubControl(gateway: StubDialer): RelayControl =
    RelayControl(
      obs      = DownObs,
      gateway  = gateway,
      sessions = AgentSessions(
        obs        = DownObs,
        gateway    = gateway,
        sessionLog = SessionLog(interval = Duration.ofHours(1), clock = Clock.systemUTC()),
      ),
      schedule = ReconnectSchedule.Prompt,
      pins     = FixedPins(pins = Set(fingerprint(GatewayText))),
    )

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

  test("the close of a replaced control channel leaves the newer channel in place") {
    val gateway = StubDialer()
    val control = stubControl(gateway = gateway)
    control.connect(): Unit
    control.connect(): Unit
    val (replaced, current) = (gateway.links(0), gateway.links(1))
    gateway.sink.closed(link = replaced, code = 1000, reason = "replaced")
    control.disconnect()
    current.closeCodes shouldBe Vector(1001)
    replaced.closeCodes shouldBe Vector.empty
  }

  test("the close of the current control channel clears it") {
    val gateway = StubDialer()
    val control = stubControl(gateway = gateway)
    control.connect(): Unit
    gateway.sink.closed(link = gateway.links(0), code = 1000, reason = "relay left")
    control.disconnect()
    gateway.links(0).closeCodes shouldBe Vector.empty
  }

  test("a second disconnect is harmless") {
    val gateway = StubDialer()
    val control = stubControl(gateway = gateway)
    control.connect(): Unit
    control.disconnect()
    control.disconnect()
    gateway.links.head.closeCodes shouldBe Vector(1001)
  }

  test("shutting the design down closes the control channel with 1001") {
    Using.resource(ScriptedRelay.start()) { relay =>
      withControl(obsUrl = s"ws://127.0.0.1:${closedPort()}", relayPort = relay.port)(_.connect()): Unit
      relay.awaitClose() shouldBe Closed(code = 1001, reason = "agent stopping")
    }
  }

  test("restarting the relay is recovered without restarting the agent") {
    withFakeObs { obsUrl =>
      val first = ScriptedRelay.listen(port = 0)
      val port  = first.port
      try
        withControl(obsUrl = obsUrl, relayPort = port) { control =>
          control.connect().fold(unreachable => fail(unreachable.detail), _ => ()): Unit
          first.nextMessage() shouldMatch { case _: AgentMessage.AgentHello => }
          first.close()
          val second = rebindRelay(port = port)
          try second.nextMessage() shouldMatch { case _: AgentMessage.AgentHello => }
          finally second.close()
        }
      finally first.close()
    }
  }

  test("an OBS status change reaches the relay within 2s") {
    val settings = FakeObsSettings.withPassword(password = Sensitive(ObsPassword))
    val fake     = FakeObsServer.start(settings = settings)
    try
      Using.resource(ScriptedRelay.start()) { relay =>
        withControl(obsUrl = fake.url, relayPort = relay.port) { control =>
          control.connect().fold(unreachable => fail(unreachable.detail), status => status.reachable shouldBe true)
          relay.nextMessage() shouldMatch { case AgentMessage.AgentHello(_, _, obs) if obs.reachable => }
          relay.send(message =
            RelayMessage.Welcome(limits = quietLimits, gatewayCertificates = Set(fingerprint(GatewayText)))
          )
          relay.nextMessage() shouldBe AgentMessage.TrustAck(gatewayCertificates = Set(fingerprint(GatewayText)))
          eventually(fake.identifiedConnections >= 1) shouldBe true
          val downAt = System.nanoTime()
          fake.stop()
          relay.nextMessage() shouldBe AgentMessage.ObsStatusChanged(obs = obsDown)
          withinBound(startNanos = downAt)
          val again = rebindObs(settings = settings.copy(port = fake.port))
          try
            val upAt = System.nanoTime()
            relay.nextMessage() shouldBe AgentMessage.ObsStatusChanged(obs = obsUp)
            withinBound(startNanos = upAt)
          finally again.close()
        }
      }
    finally fake.close()
  }

  private def withinBound(startNanos: Long): Unit =
    val elapsed = (System.nanoTime() - startNanos) / 1_000_000L
    if elapsed >= StatusBoundMillis then fail(s"the status change took $elapsed ms")

  private def rebindRelay(port: Int): ScriptedRelay = rebind(left = 50, open = () => ScriptedRelay.listen(port = port))

  private def rebindObs(settings: FakeObsSettings): FakeObsServer =
    rebind(left = 50, open = () => FakeObsServer.start(settings = settings))

  private def rebind[A](left: Int, open: () => A): A =
    scala.util.Try(open()) match
      case scala.util.Success(value)         => value
      case scala.util.Failure(_) if left > 0 =>
        Thread.sleep(20)
        rebind(left = left - 1, open = open)
      case scala.util.Failure(error) => throw error

/** An OBS that is never reachable; sessions are not opened in these tests. */
private object DownObs extends ObsConnector:
  def open(request: ObsSessionRequest, sink: ObsFrameSink): Either[SessionFailure, ObsPipe] =
    Left(SessionFailure.ObsUnreachable)

  def watch(sink: ObsFrameSink): Either[SessionFailure, ObsSight] = Left(SessionFailure.ObsUnreachable)

  def probe(): ObsStatus = ObsConnector.Unreachable

/** Hands out a new link for every dial and keeps the sink of the last one, so a test can play the connection. */
final private class StubDialer extends GatewayDialer:
  private val opened   = CopyOnWriteArrayList[StubLink]()
  private val lastSink = AtomicReference[Option[GatewayFrameSink]](None)

  def links: Vector[StubLink] = opened.asScala.toVector

  def sink: GatewayFrameSink = lastSink.get().getOrElse(throw AssertionError("nothing was dialed"))

  def dial(
    route:   String,
    headers: Map[String, String],
    sink:    GatewayFrameSink,
  ): Either[GatewayUnreachable, GatewayLink] =
    val link = StubLink()
    opened.add(link): Unit
    lastSink.set(Some(sink))
    Right(link)

final private class StubLink extends GatewayLink:
  private val codes = CopyOnWriteArrayList[Int]()

  def closeCodes: Vector[Int] = codes.asScala.toVector

  def send(frame: String): Unit = ()

  def queuedBytes: Long = 0L

  def close(code: Int, reason: String): Unit = codes.add(code): Unit

final private class FixedPins(pins: Set[CertificateFingerprint]) extends RelayPins:
  def current: Set[CertificateFingerprint] = pins

  def offer(
    offered:    Set[CertificateFingerprint],
    connection: Option[CertificateFingerprint],
  ): Set[CertificateFingerprint] = pins

  def start(): Unit = ()

  def stop(): Unit = ()
