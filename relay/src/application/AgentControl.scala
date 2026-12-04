package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.protocol.tunnel.{
  AgentMessage,
  Limits,
  ObsStatus,
  RelayMessage,
  ShutdownReason,
  TunnelProtocol,
}
import com.worxbend.obsctl.relay.domain.{
  AgentPresence,
  AgentStatus,
  CallerRole,
  ControlChannel,
  ControlEvents,
  OpenClients,
  RelayConfigSource,
}
import java.time.Duration
import java.util.concurrent.atomic.{AtomicBoolean, AtomicLong, AtomicReference}
import scala.util.control.NonFatal
import wvlet.uni.log.LogSupport

/** Holds the agent's one control channel (SPEC 4.3): a new channel replaces the open one, which is closed. The agent
  * is online once its channel has said `AgentHello`, and offline again when that channel closes. Events from a channel
  * that has been replaced are ignored, because its close may arrive after its successor opened. The sessions hear which
  * channel to use and the agent's answers to `OpenSession` through `events`.
  */
final class AgentControl(configuration: RelayConfigSource, events: ControlEvents, clients: OpenClients)
    extends AgentPresence
    with LogSupport:
  import AgentControl.*

  private val held                    = AtomicReference[Option[HeldChannel]](None)
  private val PolicyViolation         = 1008
  private val AgentCertificateRemoved = "the agent certificate was removed"

  def status: AgentStatus =
    held.get().flatMap(_.obs).fold(AgentStatus.Offline)(obs => AgentStatus.Online(obs = obs))

  def opened(channel: ControlChannel): Unit =
    opened(channel = channel, fingerprint = None)

  /** `fingerprint` is the one the route admitted. Absent for a channel a test opened directly. One that is already
    * untrusted closes with 1008 and does not replace `held`: the revocation pass still has to see that channel.
    */
  def opened(channel: ControlChannel, fingerprint: Option[CertificateFingerprint]): Unit =
    fingerprint match
      case Some(presented) if !isTrustedAgent(fingerprint = presented) =>
        channel.close(code = PolicyViolation, reason = AgentCertificateRemoved)
      case Some(_) | None =>
        val next = HeldChannel(channel = channel, obs = None, pulse = None, fingerprint = fingerprint)
        held.getAndSet(Some(next)).foreach { previous =>
          previous.pulse.foreach(_.stop())
          info("a new control channel replaces the open one")
          events.lost(channel         = previous.channel)
          previous.channel.close(code = ReplacedCode, reason = ReplacedReason)
        }

  def received(channel: ControlChannel, text: String): Unit =
    AgentMessage.fromJson(text = text) match
      case Left(error)    => refuse(channel = channel, detail = s"unreadable control message: ${error.message}")
      case Right(message) => handle(channel = channel, message = message)

  /** Control messages are JSON text (SPEC 4.3). */
  def receivedBinary(channel: ControlChannel): Unit =
    refuse(channel = channel, detail = "a binary frame; control messages are text")

  def closed(channel: ControlChannel): Unit =
    if drop(channel = channel) then info("the agent's control channel closed; the agent is offline")

  private def isTrustedAgent(fingerprint: CertificateFingerprint): Boolean =
    configuration.current.trust.roleOf(fingerprint = fingerprint).contains(CallerRole.Agent)

  /** True when the held channel presented one of `fingerprints`. A channel opened without one never matches. */
  def presentedFingerprintIsIn(fingerprints: Set[CertificateFingerprint]): Boolean =
    held.get().exists(_.fingerprint.exists(fingerprints.contains))

  /** Closes the held channel and does not close client sessions: the caller already closed them with its own code. */
  def disconnectHeld(code: Int, reason: String): Unit =
    held.get().foreach { current =>
      if detach(channel = current.channel) then current.channel.close(code = code, reason = reason)
    }

  /** A frame before AgentHello is refused, so a channel that has not been greeted is left alone. */
  def sendTrustUpdate(certificates: Set[CertificateFingerprint]): Unit =
    held.get() match
      case Some(current) if current.obs.isDefined =>
        current.channel.send(message = RelayMessage.TrustUpdate(gatewayCertificates = certificates))
      case _ => ()

  /** A ping-armed read ignores a TCP half-close until its socket timeout, so the agent needs a close frame first.
    * `Shutdown` goes out before that close. No open channel means there is nothing to tell, and the sessions still
    * close.
    */
  def release(): Unit =
    tellShutdown()
    clients.closeAll(code = ServiceRestart, reason = StoppingReason)
    held.get().foreach { current =>
      if detach(channel = current.channel) then current.channel.close(code = SilenceCode, reason = StoppingReason)
    }

  /** A dead control socket must not keep shutdown from closing sessions and the listeners. */
  private def tellShutdown(): Unit =
    held.get().foreach { current =>
      try current.channel.send(message = RelayMessage.Shutdown(reason = ShutdownReason.Draining))
      catch
        case NonFatal(error) => warn(s"the agent was not told the relay is stopping: ${error.getMessage}")
    }

  private def handle(channel: ControlChannel, message: AgentMessage): Unit =
    (standingOf(channel = channel), message) match
      case (Standing.NotHeld, _)               => ()
      case (_, hello: AgentMessage.AgentHello) => greet(channel = channel, hello = hello)
      case (Standing.AwaitingHello, _)         =>
        refuse(channel = channel, detail = "the first control message must be AgentHello")
      case (Standing.Greeted, AgentMessage.ObsStatusChanged(obs)) => val _ = record(channel = channel, obs = obs)
      case (Standing.Greeted, AgentMessage.SessionReady(sessionId, negotiatedRpcVersion)) =>
        events.sessionReady(sessionId = sessionId, negotiatedRpcVersion = negotiatedRpcVersion)
      case (Standing.Greeted, AgentMessage.SessionFailed(sessionId, reason)) =>
        events.sessionFailed(sessionId = sessionId, reason = reason)
      case (Standing.Greeted, AgentMessage.SessionEnded(sessionId, code, reason)) =>
        events.sessionEnded(sessionId = sessionId, code = code, reason = reason)
      case (Standing.Greeted, AgentMessage.Heartbeat)      => acknowledge(channel = channel)
      case (Standing.Greeted, AgentMessage.TrustAck(pins)) => logTrustAck(pins = pins)

  private def greet(channel: ControlChannel, hello: AgentMessage.AgentHello): Unit =
    if hello.protocolVersion != TunnelProtocol.Version then
      refuse(channel = channel, detail = s"unsupported tunnel protocol version ${hello.protocolVersion}")
    else if record(channel = channel, obs = hello.obs) then
      info(s"agent ${hello.agentVersion} online; OBS reachable: ${hello.obs.reachable}")
      // The sessions hear of the channel first, so an agent that has its Welcome can be sent `OpenSession`.
      events.greeted(channel = channel)
      val greeting = welcome
      channel.send(message   = greeting)
      // After Welcome is on the wire: the agent cannot answer a clock that started before it knew the interval.
      armHeartbeat(channel = channel, intervalMs = greeting.limits.pingIntervalMs)

  private def welcome: RelayMessage.Welcome =
    val config = configuration.current
    RelayMessage.Welcome(
      limits = Limits(
        pingIntervalMs       = config.limits.pingInterval.toMillis.toInt,
        sessionOpenTimeoutMs = config.limits.sessionOpenTimeout.toMillis.toInt,
        maxMessageBytes      = config.limits.maxMessageBytes,
      ),
      gatewayCertificates = config.trust.gatewayCertificates.toSet,
    )

  // The close frame carries a fixed reason: a decoder's detail can exceed the 123 bytes a close reason may hold.
  private def refuse(channel: ControlChannel, detail: String): Unit =
    warn(s"closing the agent's control channel: $detail")
    drop(channel = channel): Unit
    channel.close(code = ProtocolErrorCode, reason = ProtocolErrorReason)

  /** SPEC 4.6: the rotation script waits for this one line. Pins only, never a secret. */
  private def logTrustAck(pins: Set[CertificateFingerprint]): Unit =
    info(s"trust_ack pins=${pins.map(_.canonical).toSeq.sorted.mkString(",")}")

  private def acknowledge(channel: ControlChannel): Unit = held.get() match
    case Some(current) if current.channel == channel =>
      current.pulse.foreach(_.heard())
      channel.send(message = RelayMessage.HeartbeatAck)
    case _ => ()

  private def armHeartbeat(channel: ControlChannel, intervalMs: Int): Unit =
    val pulse = Pulse(intervalNanos = intervalMs.toLong * 1_000_000L)
    val armed = held.updateAndGet {
      case Some(current) if current.channel == channel => Some(current.copy(pulse = Some(pulse)))
      case other                                       => other
    }
    if armed.exists(current => current.channel == channel && current.pulse.contains(pulse)) then
      val _ = Thread.ofVirtual().start(() => pulse.watch(onSilence = () => lostHeartbeat(channel = channel)))
    else pulse.stop()

  /** Uni's client does not deliver `onClose` when the peer keeps TCP open and stops answering (T0.5 difference 3). */
  private def lostHeartbeat(channel: ControlChannel): Unit =
    if drop(channel = channel) then
      warn("no heartbeat from the agent; closing its control channel")
      channel.close(code = SilenceCode, reason = SilenceReason)

  /** True when `channel` was the one held. A replacement calls `lost` itself and must not close client sessions. */
  private def drop(channel: ControlChannel): Boolean =
    val detached = detach(channel = channel)
    if detached then clients.closeAll(code = ServiceRestart, reason = ControlLostReason)
    detached

  /** Stops the heartbeat watch of `channel` when it is the one held. Does not close client sessions. */
  private def detach(channel: ControlChannel): Boolean =
    val removed = held.getAndUpdate(_.filterNot(_.channel == channel)).filter(_.channel == channel)
    removed.foreach { gone =>
      gone.pulse.foreach(_.stop())
      events.lost(channel = gone.channel)
    }
    removed.isDefined

  private def standingOf(channel: ControlChannel): Standing =
    held.get() match
      case Some(current) if current.channel == channel =>
        current.obs.fold(Standing.AwaitingHello)(_ => Standing.Greeted)
      case _ => Standing.NotHeld

  /** Returns whether `channel` is still the one held, and so whether `obs` was recorded. */
  private def record(channel: ControlChannel, obs: ObsStatus): Boolean =
    held
      .updateAndGet {
        case Some(current) if current.channel == channel => Some(current.copy(obs = Some(obs)))
        case other                                       => other
      }
      .exists(_.channel == channel)

object AgentControl:
  val ReplacedCode: Int           = 1000
  val ReplacedReason: String      = "replaced by a newer control channel"
  val ProtocolErrorCode: Int      = 1002
  val ProtocolErrorReason: String = "protocol error"
  val ServiceRestart: Int         = 1012
  val ControlLostReason: String   = "the agent's control channel closed"
  val SilenceCode: Int            = 1001
  val SilenceReason: String       = "no heartbeat"
  val StoppingReason: String      = "relay stopping"

  /** Three intervals with no `Heartbeat` and the agent is lost (SPEC 4.3 rule 7). */
  val MissedHeartbeats: Int = 3

  final private case class HeldChannel(
    channel:     ControlChannel,
    obs:         Option[ObsStatus],
    pulse:       Option[Pulse],
    fingerprint: Option[CertificateFingerprint],
  )

  /** Wakes at the silence deadline and looks again, so a `Heartbeat` during the sleep is not missed. */
  final private class Pulse(intervalNanos: Long):
    private val heardAt = AtomicLong(System.nanoTime())
    private val running = AtomicBoolean(true)

    def heard(): Unit = heardAt.set(System.nanoTime())

    def stop(): Unit = running.set(false)

    def watch(onSilence: () => Unit): Unit =
      while running.get() do
        val remaining = remainingMillis
        if remaining == 0 then
          if quiet() then
            running.set(false)
            onSilence()
        else Thread.sleep(Duration.ofMillis(remaining))

    private def remainingMillis: Long =
      val left = MissedHeartbeats.toLong * intervalNanos - (System.nanoTime() - heardAt.get())
      if left <= 0 then 0L else (left + 999_999L) / 1_000_000L

    private def quiet(): Boolean =
      System.nanoTime() - heardAt.get() >= MissedHeartbeats.toLong * intervalNanos

  private enum Standing:
    case NotHeld
    case AwaitingHello
    case Greeted
