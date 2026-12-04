package com.worxbend.obsctl.agent.application

import com.worxbend.obsctl.agent.domain.{
  AgentCloseCode,
  AgentRelease,
  GatewayDialer,
  GatewayFrameSink,
  GatewayLink,
  GatewayUnreachable,
  ObsConnector,
  OutboundBound,
  RelayPins,
}
import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, Limits, ObsStatus, RelayMessage, TunnelProtocol}
import java.time.Duration
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.util.control.NonFatal
import wvlet.uni.log.LogSupport

/** The agent's side of the control channel (SPEC 4.3): it probes OBS once, opens the channel, says `AgentHello`, and
  * keeps the `limits` of the relay's `Welcome`. It hands `OpenSession` and `CancelSession` to the sessions and carries
  * their answers back on the channel the request came on. A frame it cannot read ends the channel. After a channel
  * that was up is lost, it dials again with capped backoff. The first dial does not retry: a relay that is down at
  * start is `GatewayUnreachable`.
  */
final class RelayControl(
  obs:      ObsConnector,
  gateway:  GatewayDialer,
  sessions: AgentSessions,
  schedule: ReconnectSchedule,
  pins:     RelayPins,
) extends LogSupport:
  import RelayControl.*

  private val openChannel                 = AtomicReference[Option[GatewayLink]](None)
  private val welcome                     = AtomicReference[Option[Limits]](None)
  private val beat                        = AtomicReference[Option[Beat]](None)
  private val reconnect                   = AtomicReference[Option[Thread]](None)
  private val stopping                    = AtomicBoolean(false)
  private val gate                        = new Object
  private var greeted                     = false
  private var reported: Option[ObsStatus] = None
  private var latest: Option[ObsStatus]   = None
  private val monitor                     = ObsMonitor(obs = obs, schedule = schedule, report = noteObs)

  /** Returns what the probe saw of OBS, which `AgentHello` carries (rule 5). */
  def connect(): Either[GatewayUnreachable, ObsStatus] =
    dialOnce().map { status =>
      monitor.start()
      status
    }

  /** The relay's limits, once it has answered `AgentHello` with `Welcome`. */
  def limits: Option[Limits] = welcome.get()

  /** Stops sessions, the monitor and the reconnect loop, and closes the control channel. A second call does nothing. */
  def disconnect(): Unit =
    if stopping.compareAndSet(false, true) then
      stopBeat()
      wake()
      reconnect.getAndSet(None).foreach(_.interrupt())
      sessions.stopAll()
      dropChannel(reason = GoingAwayReason)
      monitor.stop()

  private def dialOnce(): Either[GatewayUnreachable, ObsStatus] =
    val status = obs.probe()
    gateway.dial(route = TunnelProtocol.Routes.Control, headers = Map.empty, sink = ControlFrames).map { opened =>
      rememberHello(status = status, channel = opened)
      opened.send(frame    = hello(status = status).toJson)
      status
    }

  private def hello(status: ObsStatus): AgentMessage =
    AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = AgentRelease.Version, obs = status)

  /** `AgentHello` already carried `status`, so a matching monitor report is not sent again. */
  private def rememberHello(status: ObsStatus, channel: GatewayLink): Unit = gate.synchronized:
    openChannel.set(Some(channel))
    greeted  = false
    reported = Some(status)

  private def handle(channel: GatewayLink, message: RelayMessage): Unit = message match
    case RelayMessage.Welcome(limits, certificates) =>
      welcome.set(Some(limits))
      info("the relay welcomed the agent; it is online")
      gate.synchronized { greeted = true }
      acknowledge(channel = channel, offered    = certificates)
      startBeat(channel   = channel, intervalMs = limits.pingIntervalMs)
      flushStatus()
    case request: RelayMessage.OpenSession =>
      sessions.open(request = request, reply = answer => sendBounded(channel = channel, frame = answer.toJson))
    case RelayMessage.CancelSession(sessionId)  => sessions.cancel(sessionId = sessionId)
    case RelayMessage.HeartbeatAck              => beat.get().foreach(_.ack())
    case RelayMessage.TrustUpdate(certificates) => acknowledge(channel = channel, offered = certificates)
    // The channel closing is what reconnects.
    case _: RelayMessage.Shutdown => ()

  /** Rule 6. The ack names the set still held, whether or not the offer was stored. */
  private def acknowledge(channel: GatewayLink, offered: Set[CertificateFingerprint]): Unit =
    val held = pins.offer(offered = offered, connection = channel.relayFingerprint)
    sendBounded(channel = channel, frame = AgentMessage.TrustAck(gatewayCertificates = held).toJson)

  private def noteObs(status: ObsStatus): Unit =
    try
      gate.synchronized { latest = Some(status) }
      flushStatus()
    catch case NonFatal(error) => warn(s"OBS status was not reported: ${error.getMessage}")

  private def flushStatus(): Unit =
    pendingStatus().foreach { case (channel, frame) => sendBounded(channel = channel, frame = frame) }

  private def pendingStatus(): Option[(GatewayLink, String)] = gate.synchronized:
    if !greeted then None
    else
      latest.filterNot(status => reported.contains(status)).flatMap { status =>
        openChannel.get().map { channel =>
          reported = Some(status)
          (channel, AgentMessage.ObsStatusChanged(obs = status).toJson)
        }
      }

  private def sendBounded(channel: GatewayLink, frame: String): Unit =
    if OutboundBound.exceeds(queuedBytes = channel.queuedBytes, frame = frame) then
      warn("the control channel queue is full; closing it")
      channel.close(code = AgentCloseCode.GoingAway, reason = OutboundBound.FullReason)
    else channel.send(frame = frame)

  // The close frame carries a fixed reason: a decoder's detail can exceed the 123 bytes a close reason may hold.
  private def refuse(channel: GatewayLink, detail: String): Unit =
    warn(s"closing the control channel: $detail")
    channel.close(code = RefusedCode, reason = RefusedReason)

  private object ControlFrames extends GatewayFrameSink:
    def received(link: GatewayLink, frame: String): Unit =
      RelayMessage.fromJson(text = frame) match
        case Left(error)    => refuse(channel = link, detail = s"unreadable control message: ${error.message}")
        case Right(message) => handle(channel = link, message = message)

    def receivedBinary(link: GatewayLink): Unit =
      refuse(channel = link, detail = "a binary frame; control messages are text")

    def closed(link: GatewayLink, code: Int, reason: String): Unit =
      if openChannel.getAndUpdate(held => held.filterNot(_ == link)).contains(link) then
        stopBeat()
        warn(s"the control channel closed with $code '$reason'")
        if !stopping.get() then sessions.stopAll()
        lostChannel()
      else info(s"a control channel the agent no longer uses closed with $code '$reason'")

  private def startBeat(channel: GatewayLink, intervalMs: Int): Unit =
    stopBeat()
    val pulse = Beat(intervalNanos = intervalMs.toLong * 1_000_000L)
    beat.set(Some(pulse))
    val _ = Thread.ofVirtual().start { () =>
      pulse.run(
        send   = () => sendBounded(channel = channel, frame = AgentMessage.Heartbeat.toJson),
        onLost = () => lose(channel = channel, pulse = pulse),
      )
    }

  /** Closes the control channel itself: Uni's client sends no `onClose` when the peer stays silent (T0.5 difference 3). */
  private def lose(channel: GatewayLink, pulse: Beat): Unit =
    if beat.getAndUpdate(_.filterNot(_ == pulse)).contains(pulse) then
      if openChannel.getAndUpdate(_.filterNot(_ == channel)).contains(channel) then
        warn("no heartbeat from the relay; the agent is offline")
        sessions.stopAll()
        channel.close(code = AgentCloseCode.GoingAway, reason = LostRelayReason)
        lostChannel()

  /** One loop from the first loss until shutdown. A drop during a dial is waited on, not missed. */
  private def lostChannel(): Unit =
    wake()
    if !stopping.get() then
      val thread = Thread.ofVirtual().name("relay-reconnect").unstarted(() => reconnectLoop())
      if reconnect.compareAndSet(None, Some(thread)) then thread.start()

  private def reconnectLoop(): Unit =
    try
      while !stopping.get() do
        if openChannel.get().isEmpty then recover()
        if !stopping.get() then waitWhileOnline()
    catch case _: InterruptedException | _: ReconnectSchedule.Stopped => ()

  private def recover(): Unit =
    ReconnectSchedule.attempts(schedule = schedule).run {
      if stopping.get() then throw ReconnectSchedule.Stopped()
      dialOnce() match
        case Left(_)  => throw ReconnectSchedule.Lost()
        case Right(_) =>
          if stopping.get() then
            dropChannel(reason = GoingAwayReason)
            throw ReconnectSchedule.Stopped()
    }

  private def waitWhileOnline(): Unit = gate.synchronized:
    while openChannel.get().isDefined && !stopping.get() do gate.wait()

  private def wake(): Unit = gate.synchronized { gate.notifyAll() }

  private def dropChannel(reason: String): Unit =
    openChannel.getAndSet(None).foreach(_.close(code = AgentCloseCode.GoingAway, reason = reason))

  private def stopBeat(): Unit = beat.getAndSet(None).foreach(_.stop())

object RelayControl:
  /** Rule 8 of SPEC 4.3 has the relay close with 1002, but the JDK WebSocket client under Uni refuses to send 1002 and
    * drops the close; 1008 is the standard code for a refused message that a client may send.
    */
  val RefusedCode: Int        = 1008
  val RefusedReason: String   = "protocol error"
  val GoingAwayReason: String = "agent stopping"
  val LostRelayReason: String = "no heartbeat from the relay"

  /** Three intervals with no `HeartbeatAck` and the relay is lost (SPEC 4.3 rule 7). */
  val MissedHeartbeats: Int = 3

  /** Sends `Heartbeat` every interval. The first one waits an interval, so it sits inside the three-interval budget. */
  final private class Beat(intervalNanos: Long):
    private val ackedAt    = AtomicLong(System.nanoTime())
    private val running    = AtomicBoolean(true)
    private val nextSendAt = AtomicLong(System.nanoTime() + intervalNanos)

    def ack(): Unit = ackedAt.set(System.nanoTime())

    def stop(): Unit = running.set(false)

    def run(send: () => Unit, onLost: () => Unit): Unit =
      while running.get() do
        val now       = System.nanoTime()
        val untilDead = ackedAt.get() + MissedHeartbeats.toLong * intervalNanos - now
        val untilSend = nextSendAt.get() - now
        if untilDead <= 0 then
          if System.nanoTime() >= ackedAt.get() + MissedHeartbeats.toLong * intervalNanos then
            running.set(false)
            onLost()
        else if untilSend <= 0 then sendHeartbeat(send = send, onLost = onLost)
        else Thread.sleep(Duration.ofNanos(untilDead.min(untilSend)))

    private def sendHeartbeat(send: () => Unit, onLost: () => Unit): Unit =
      if running.get() then
        try
          send()
          nextSendAt.set(System.nanoTime() + intervalNanos)
        catch
          case NonFatal(_) =>
            running.set(false)
            onLost()
