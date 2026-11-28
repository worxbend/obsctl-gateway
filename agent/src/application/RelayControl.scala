package com.worxbend.obsctl.agent.application

import com.worxbend.obsctl.agent.domain.{
  AgentRelease,
  GatewayDialer,
  GatewayFrameSink,
  GatewayLink,
  GatewayUnreachable,
  ObsConnector,
}
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, Limits, ObsStatus, RelayMessage, TunnelProtocol}
import java.util.concurrent.atomic.AtomicReference
import wvlet.uni.log.LogSupport

/** The agent's side of the control channel (SPEC 4.3): it probes OBS once, opens the channel, says `AgentHello`, and
  * keeps the `limits` of the relay's `Welcome`. It hands `OpenSession` and `CancelSession` to the sessions and carries
  * their answers back on the channel the request came on. A frame it cannot read ends the channel.
  */
final class RelayControl(obs: ObsConnector, gateway: GatewayDialer, sessions: AgentSessions) extends LogSupport:
  import RelayControl.*

  private val openChannel = AtomicReference[Option[GatewayLink]](None)
  private val welcome     = AtomicReference[Option[Limits]](None)

  /** Returns what the probe saw of OBS, which `AgentHello` carries (rule 5). */
  def connect(): Either[GatewayUnreachable, ObsStatus] =
    val status = obs.probe()
    gateway.dial(route = TunnelProtocol.Routes.Control, headers = Map.empty, sink = ControlFrames).map { opened =>
      openChannel.set(Some(opened))
      opened.send(frame = hello(status = status).toJson)
      status
    }

  /** The relay's limits, once it has answered `AgentHello` with `Welcome`. */
  def limits: Option[Limits] = welcome.get()

  def disconnect(): Unit = openChannel.getAndSet(None).foreach(_.close(code = GoingAwayCode, reason = GoingAwayReason))

  private def hello(status: ObsStatus): AgentMessage =
    AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = AgentRelease.Version, obs = status)

  private def handle(channel: GatewayLink, message: RelayMessage): Unit = message match
    case RelayMessage.Welcome(limits, _) =>
      welcome.set(Some(limits))
      info("the relay welcomed the agent; it is online")
    case request: RelayMessage.OpenSession =>
      sessions.open(request = request, reply = answer => channel.send(frame = answer.toJson))
    case RelayMessage.CancelSession(sessionId) => sessions.cancel(sessionId = sessionId)
    // Its pin set is applied by T3.6, heartbeats by T2.2, shutdown by T2.4.
    case _: RelayMessage.TrustUpdate | RelayMessage.HeartbeatAck | _: RelayMessage.Shutdown => ()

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

    // A channel that closes after a newer one opened leaves the newer one in place. Reconnecting is T2.4; until then
    // the agent stays offline.
    def closed(link: GatewayLink, code: Int, reason: String): Unit =
      if openChannel.getAndUpdate(held => held.filterNot(_ == link)).contains(link) then
        warn(s"the control channel closed with $code '$reason'; the agent is offline")
      else info(s"a control channel the agent no longer uses closed with $code '$reason'")

object RelayControl:
  /** Rule 8 of SPEC 4.3 has the relay close with 1002, but the JDK WebSocket client under Uni refuses to send 1002 and
    * drops the close; 1008 is the standard code for a refused message that a client may send.
    */
  val RefusedCode: Int        = 1008
  val RefusedReason: String   = "protocol error"
  val GoingAwayCode: Int      = 1001
  val GoingAwayReason: String = "agent stopping"
