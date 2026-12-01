package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, Limits, ObsStatus, RelayMessage, TunnelProtocol}
import com.worxbend.obsctl.relay.domain.{
  AgentPresence,
  AgentStatus,
  ControlChannel,
  ControlEvents,
  OpenClients,
  RelayConfigSource,
}
import java.util.concurrent.atomic.AtomicReference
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

  private val held = AtomicReference[Option[HeldChannel]](None)

  def status: AgentStatus =
    held.get().flatMap(_.obs).fold(AgentStatus.Offline)(obs => AgentStatus.Online(obs = obs))

  def opened(channel: ControlChannel): Unit =
    held.getAndSet(Some(HeldChannel(channel = channel, obs = None))).foreach { previous =>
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
      // Handled by later tasks: heartbeats (T2.2) and TrustAck (T3.4).
      case (Standing.Greeted, AgentMessage.Heartbeat | AgentMessage.TrustAck(_)) => ()

  private def greet(channel: ControlChannel, hello: AgentMessage.AgentHello): Unit =
    if hello.protocolVersion != TunnelProtocol.Version then
      refuse(channel = channel, detail = s"unsupported tunnel protocol version ${hello.protocolVersion}")
    else if record(channel = channel, obs = hello.obs) then
      info(s"agent ${hello.agentVersion} online; OBS reachable: ${hello.obs.reachable}")
      // The sessions hear of the channel first, so an agent that has its Welcome can be sent `OpenSession`.
      events.greeted(channel = channel)
      channel.send(message   = welcome)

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

  /** True when `channel` was the one held. A replacement calls `lost` itself and must not close client sessions. */
  private def drop(channel: ControlChannel): Boolean =
    val forgotten = forget(channel = channel)
    if forgotten then
      events.lost(channel   = channel)
      clients.closeAll(code = ServiceRestart, reason = ControlLostReason)
    forgotten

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

  /** Returns whether `channel` was the one held. */
  private def forget(channel: ControlChannel): Boolean =
    held.getAndUpdate(_.filterNot(_.channel == channel)).exists(_.channel == channel)

object AgentControl:
  val ReplacedCode: Int           = 1000
  val ReplacedReason: String      = "replaced by a newer control channel"
  val ProtocolErrorCode: Int      = 1002
  val ProtocolErrorReason: String = "protocol error"
  val ServiceRestart: Int         = 1012
  val ControlLostReason: String   = "the agent's control channel closed"

  final private case class HeldChannel(channel: ControlChannel, obs: Option[ObsStatus])

  private enum Standing:
    case NotHeld
    case AwaitingHello
    case Greeted
