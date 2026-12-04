package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.protocol.tunnel.{
  AgentMessage,
  Limits,
  ObsStatus,
  RelayMessage,
  SessionFailure,
  SessionId,
  TunnelProtocol,
}
import com.worxbend.obsctl.relay.RelayConfigFixture.{digest, fingerprint, load, ExampleYaml, GatewayText}
import com.worxbend.obsctl.relay.adapter.FixedRelayConfigSource
import com.worxbend.obsctl.relay.domain.{AgentStatus, ControlChannel, ControlEvents, OpenClients}
import java.security.SecureRandom
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.{Handler, Level, Logger, LogRecord}
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*
import wvlet.uni.test.*

class AgentControlTest extends UniTest:
  final private case class Closed(code: Int, reason: String)

  final private class FakeChannel extends ControlChannel:
    val sent: ArrayBuffer[RelayMessage] = ArrayBuffer.empty
    val closes: ArrayBuffer[Closed]     = ArrayBuffer.empty

    def send(message: RelayMessage): Unit = sent += message

    def close(code: Int, reason: String): Unit = closes += Closed(code = code, reason = reason)

  /** What the control told the sessions, in order. */
  final private class FakeEvents extends ControlEvents:
    val heard: ArrayBuffer[String] = ArrayBuffer.empty

    def greeted(channel: ControlChannel): Unit = heard += s"greeted ${System.identityHashCode(channel)}"

    def lost(channel: ControlChannel): Unit = heard += s"lost ${System.identityHashCode(channel)}"

    def sessionReady(sessionId: SessionId, negotiatedRpcVersion: Int): Unit =
      heard += s"ready ${sessionId.text} $negotiatedRpcVersion"

    def sessionFailed(sessionId: SessionId, reason: SessionFailure): Unit = heard += s"failed ${sessionId.text} $reason"

    def sessionEnded(sessionId: SessionId, code: Option[Int], reason: String): Unit =
      val rendered = code.fold("none")(_.toString)
      val text     =
        if reason.isEmpty then s"ended ${sessionId.text} $rendered" else s"ended ${sessionId.text} $rendered $reason"
      heard += text

  final private class RecordingClients extends OpenClients:
    val closes: ArrayBuffer[Closed] = ArrayBuffer.empty

    def closeAll(code: Int, reason: String): Unit = closes += Closed(code = code, reason = reason)

    def closePlainDoor(code: Int, reason: String): Unit = ()

    def closeCertificate(fingerprint: CertificateFingerprint, code: Int, reason: String): Unit = ()

  private def named(event: String, channel: ControlChannel): String = s"$event ${System.identityHashCode(channel)}"

  private val sessionId = SessionId.generate(random = SecureRandom())

  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )
  private val obsDown =
    ObsStatus(reachable = false, obsStudioVersion = None, obsWebSocketVersion = None, rpcVersion = None)

  private val protocolError = Closed(code = 1002, reason = "protocol error")

  private def newControl(events: ControlEvents, clients: OpenClients): AgentControl =
    AgentControl(
      configuration = FixedRelayConfigSource(load(yaml = ExampleYaml)),
      events        = events,
      clients       = clients,
    )

  private def newControl(events: ControlEvents): AgentControl =
    newControl(events = events, clients = RecordingClients())

  private def newControl(): AgentControl = newControl(events = FakeEvents())

  private def logged(body: => Unit): Vector[String] =
    val records = ConcurrentLinkedQueue[String]()
    val handler = new Handler:
      setLevel(Level.ALL)
      override def publish(record: LogRecord): Unit = records.add(record.getMessage): Unit
      override def flush(): Unit                    = ()
      override def close(): Unit                    = ()
    val root = Logger.getLogger("")
    root.addHandler(handler)
    try
      body
      records.asScala.toVector
    finally root.removeHandler(handler)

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

  test("the sessions hear the greeted channel, then its loss on close") {
    val events  = FakeEvents()
    val control = newControl(events = events)
    val channel = FakeChannel()
    control.opened(channel = channel)
    events.heard shouldBe empty
    control.received(channel = channel, text = hello(obs = obsUp))
    control.closed(channel   = channel)
    events.heard.toSeq shouldBe
      Seq(named(event = "greeted", channel = channel), named(event = "lost", channel = channel))
  }

  test("the sessions hear that a replaced or refused channel is lost") {
    val events          = FakeEvents()
    val control         = newControl(events = events)
    val first           = FakeChannel()
    val second          = FakeChannel()
    control.opened(channel         = first)
    control.received(channel       = first, text = hello(obs = obsUp))
    control.opened(channel         = second)
    control.receivedBinary(channel = second)
    events.heard.toSeq shouldBe Seq(
      named(event = "greeted", channel = first),
      named(event = "lost", channel    = first),
      named(event = "lost", channel    = second),
    )
  }

  test("SessionReady and SessionFailed on the greeted channel reach the sessions") {
    val events    = FakeEvents()
    val control   = newControl(events = events)
    val channel   = FakeChannel()
    control.opened(channel   = channel)
    control.received(channel = channel, text = hello(obs = obsUp))
    control.received(
      channel = channel,
      text    = AgentMessage.SessionReady(sessionId = sessionId, negotiatedRpcVersion = 1).toJson,
    )
    control.received(
      channel = channel,
      text    = AgentMessage.SessionFailed(sessionId = sessionId, reason = SessionFailure.ObsAuthFailed).toJson,
    )
    events.heard.toSeq.drop(1) shouldBe Seq(s"ready ${sessionId.text} 1", s"failed ${sessionId.text} ObsAuthFailed")
  }

  test("SessionEnded on the greeted channel reaches the sessions") {
    val events    = FakeEvents()
    val control   = newControl(events = events)
    val channel   = FakeChannel()
    control.opened(channel   = channel)
    control.received(channel = channel, text = hello(obs = obsUp))
    control.received(
      channel = channel,
      text = AgentMessage.SessionEnded(sessionId = sessionId, code = Some(4008), reason = "already identified").toJson,
    )
    control.received(
      channel = channel,
      text    = AgentMessage.SessionEnded(sessionId = sessionId, code = None, reason = "").toJson,
    )
    events.heard.toSeq.drop(1) shouldBe Seq(
      s"ended ${sessionId.text} 4008 already identified",
      s"ended ${sessionId.text} none",
    )
  }

  test("a control channel that closes, and was not replaced, closes every client session with 1012") {
    val clients   = RecordingClients()
    val control   = newControl(events = FakeEvents(), clients = clients)
    val channel   = FakeChannel()
    control.opened(channel   = channel)
    control.received(channel = channel, text = hello(obs = obsUp))
    clients.closes shouldBe empty
    control.closed(channel = channel)
    clients.closes.toSeq shouldBe
      Seq(Closed(code = AgentControl.ServiceRestart, reason = AgentControl.ControlLostReason))
  }

  test("replacing the control channel does not close client sessions") {
    val clients   = RecordingClients()
    val control   = newControl(events = FakeEvents(), clients = clients)
    val first     = FakeChannel()
    val second    = FakeChannel()
    control.opened(channel   = first)
    control.received(channel = first, text = hello(obs = obsUp))
    control.opened(channel   = second)
    control.closed(channel   = first)
    clients.closes shouldBe empty
    control.receivedBinary(channel = second)
    clients.closes.toSeq shouldBe
      Seq(Closed(code = AgentControl.ServiceRestart, reason = AgentControl.ControlLostReason))
  }

  test("TrustAck is logged as trust_ack pins and does not answer or close") {
    val control   = newControl()
    val channel   = FakeChannel()
    val first     = fingerprint(GatewayText)
    val second    = fingerprint(digest(start = "aa11"))
    val pins      = Seq(first, second).map(_.canonical).sorted.mkString(",")
    control.opened(channel   = channel)
    control.received(channel = channel, text = hello(obs = obsUp))
    val lines     = logged {
      control.received(
        channel = channel,
        text    = AgentMessage.TrustAck(gatewayCertificates = Set(second, first)).toJson,
      )
    }
    lines.exists(_ == s"trust_ack pins=$pins") shouldBe true
    channel.sent.length shouldBe 1
    channel.closes shouldBe empty
    control.status shouldBe AgentStatus.Online(obs = obsUp)
  }

  test("Heartbeat is answered with HeartbeatAck and leaves the agent online") {
    val control   = newControl()
    val channel   = FakeChannel()
    control.opened(channel   = channel)
    control.received(channel = channel, text = hello(obs = obsUp))
    control.received(channel = channel, text = AgentMessage.Heartbeat.toJson)
    channel.sent.toSeq shouldBe Seq(
      RelayMessage.Welcome(
        limits              = Limits(pingIntervalMs = 5000, sessionOpenTimeoutMs = 2000, maxMessageBytes = 4194304),
        gatewayCertificates = Set(fingerprint(GatewayText)),
      ),
      RelayMessage.HeartbeatAck,
    )
    channel.closes shouldBe empty
    control.status shouldBe AgentStatus.Online(obs = obsUp)
  }

  test("release with no agent closes client sessions with 1012 and does not wait for one") {
    val clients = RecordingClients()
    val control = newControl(events = FakeEvents(), clients = clients)
    control.release()
    clients.closes.toSeq shouldBe Seq(Closed(code = AgentControl.ServiceRestart, reason = AgentControl.StoppingReason))
  }

  test("release sends Shutdown before it closes the control channel, then closes sessions with 1012") {
    val trace   = ArrayBuffer.empty[String]
    val clients = new OpenClients:
      def closeAll(code:       Int, reason: String): Unit = trace += s"clients $code $reason"
      def closePlainDoor(code: Int, reason: String): Unit = ()
      def closeCertificate(fingerprint: CertificateFingerprint, code: Int, reason: String): Unit = ()
    val control = newControl(events = FakeEvents(), clients = clients)
    val channel = new ControlChannel:
      def send(message: RelayMessage): Unit =
        trace +=
          (message match
            case _: RelayMessage.Shutdown => "shutdown"
            case _                        => "other")
      def close(code: Int, reason: String): Unit = trace += "channel-closed"
    control.opened(channel   = channel)
    control.received(channel = channel, text = hello(obs = obsUp))
    trace.clear()
    control.release()
    trace.toSeq shouldBe Seq(
      "shutdown",
      s"clients ${AgentControl.ServiceRestart} ${AgentControl.StoppingReason}",
      "channel-closed",
    )
  }
