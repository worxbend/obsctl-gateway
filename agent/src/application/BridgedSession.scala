package com.worxbend.obsctl.agent.application

import com.worxbend.obsctl.agent.domain.{
  AgentCloseCode,
  GatewayDialer,
  GatewayFrameSink,
  GatewayLink,
  ObsConnector,
  ObsFrameSink,
  ObsPipe,
  ObsSessionRequest,
  OutboundBound,
}
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, RelayMessage, SessionFailure, TunnelProtocol}
import java.nio.charset.StandardCharsets
import wvlet.uni.log.LogSupport

/** One client session on the agent's side (SPEC 4.3 rules 1 to 4): the OBS connection, then the data channel, then
  * `SessionReady`; after that, frames pass unchanged both ways until either side closes, and the close ends the other.
  *
  * The two connections call in on their own threads and `establish` runs on a third, so every change of `phase` holds
  * this session's lock. The lock also orders frames that arrive before the data channel is open, so `phase` is one
  * var under that lock rather than a second scheme beside it. Uni's client `send` and `close` only queue (F19), so
  * nothing blocks while the lock is held.
  */
final private[application] class BridgedSession(
  request:    RelayMessage.OpenSession,
  reply:      AgentMessage => Unit,
  onEnd:      () => Unit,
  sessionLog: SessionLog,
) extends LogSupport:
  import BridgedSession.*

  // The lock orders frames that arrive before the data channel is open. One var, not a lock plus an atomic.
  private var phase: Phase = Phase.Opening(pipe = None, early = Vector.empty, earlyBytes = 0L)

  private val sessionId = request.sessionId

  /** True once `SessionReady` was handed to the relay. `SessionFailed` is only for a session the relay has not been
    * told is ready, so a defect after this stays a close and not a failure.
    */
  def relayWasTold: Boolean = guarded:
    phase match
      case Phase.Bridging(_, _, announced) => announced
      case _                               => false

  /** Blocks until the session is bridged or has failed; the relay hears which over the control channel. */
  def establish(obs: ObsConnector, gateway: GatewayDialer): Unit =
    val obsRequest =
      ObsSessionRequest(rpcVersion = request.rpcVersion, eventSubscriptions = request.eventSubscriptions)
    obs.open(request = obsRequest, sink = ObsSide) match
      case Left(failure) =>
        if end(ending       = Ending.Stopped, code = AgentCloseCode.GoingAway, reason = "OBS refused") then
          tellFailed(reason = failure)
      case Right(pipe) =>
        if adopt(pipe = pipe) then bridge(gateway = gateway, pipe = pipe) else reportEarlyEnd()

  /** `CancelSession`: the relay gave up on the session. */
  def cancel(): Unit = end(ending = Ending.Stopped, code = AgentCloseCode.Normal, reason = "session cancelled"): Unit

  /** The agent is shutting down. */
  def stop(): Unit = end(ending = Ending.Stopped, code = AgentCloseCode.GoingAway, reason = "agent stopping"): Unit

  private def bridge(gateway: GatewayDialer, pipe: ObsPipe): Unit =
    val headers = Map(TunnelProtocol.Headers.Session -> sessionId.text)
    gateway.dial(route = TunnelProtocol.Routes.Data, headers = headers, sink = DataSide) match
      case Left(unreachable) =>
        warn(s"session ${sessionId.text}: the data channel did not open: ${unreachable.detail}")
        if end(ending       = Ending.Stopped, code = AgentCloseCode.GoingAway, reason = "no data channel") then
          tellFailed(reason = SessionFailure.Internal)
        // `end` is false when OBS already closed during the dial. The relay is still waiting (SPEC 4.3 rule 9).
        else reportEarlyEnd()
      case Right(link) =>
        // Rule 2: the data channel is open before the relay hears `SessionReady`.
        if attach(link = link) then announce(pipe = pipe) else reportEarlyEnd()

  /** False when the session ended while OBS was being opened; the pipe is then closed with the code it ended with. */
  private def adopt(pipe: ObsPipe): Boolean = guarded:
    phase match
      case Phase.Opening(_, early, earlyBytes) =>
        phase = Phase.Opening(pipe = Some(pipe), early = early, earlyBytes = earlyBytes)
        true
      case Phase.Ended(_, code, reason) =>
        pipe.close(code = AgentCloseCode.sendable(code), reason = reason)
        false
      case Phase.Bridging(_, _, _) => throw IllegalStateException("a session adopts its OBS connection once")

  /** Sends what OBS said so far, then bridges. False when the session ended while the channel was being opened. */
  private def attach(link: GatewayLink): Boolean = guarded:
    phase match
      case Phase.Opening(Some(pipe), early, _) =>
        phase = Phase.Bridging(pipe = pipe, link = link, announced = false)
        early.foreach(frame => offer(queuedBytes = link.queuedBytes, frame = frame, send = link.send))
        phase match
          case _: Phase.Bridging => true
          case _: Phase.Ended    => false
          case _: Phase.Opening  => throw IllegalStateException("flushing early frames ended the opening")
      case Phase.Ended(ending, code, reason) =>
        if ending != Ending.DataChannelClosed then link.close(code = AgentCloseCode.sendable(code), reason = reason)
        false
      case Phase.Opening(None, _, _) | Phase.Bridging(_, _, _) =>
        throw IllegalStateException("a session attaches its data channel once, after its OBS connection")

  /** Tells the relay the session is ready, unless OBS closed between attaching the data channel and here. */
  private def announce(pipe: ObsPipe): Unit = guarded:
    phase match
      case current @ Phase.Bridging(_, _, false) =>
        phase = current.copy(announced = true)
        reply(AgentMessage.SessionReady(sessionId = sessionId, negotiatedRpcVersion = pipe.negotiatedRpcVersion))
      case Phase.Ended(Ending.ObsClosed, _, _) =>
        tellFailed(reason = SessionFailure.ObsUnreachable)
      case _ => ()

  // OBS went away after Identified but before `SessionReady`: the relay is still waiting for an answer.
  private def reportEarlyEnd(): Unit = guarded:
    phase match
      case Phase.Ended(Ending.ObsClosed, _, _) =>
        tellFailed(reason = SessionFailure.ObsUnreachable)
      case _ => ()

  /** Ends the session once, closing each side that did not end it itself; true for the call that ended it. */
  private def end(ending: Ending, code: Int, reason: String): Boolean = guarded:
    phase match
      case _: Phase.Ended => false
      case open           =>
        // Only a session the relay was told is ready has a close code to carry. OBS's code may be one this client
        // cannot send, so it goes in the message and the data channel is closed with a code the JDK client allows.
        val tellRelay = ending == Ending.ObsClosed && announcedOf(phase = open)
        phase = Phase.Ended(ending = ending, code = code, reason = reason)
        if tellRelay then
          reply(
            AgentMessage.SessionEnded(
              sessionId = sessionId,
              code      = AgentCloseCode.sentByPeer(code),
              reason    = reason,
            )
          )
        val forwarded = AgentCloseCode.sendable(code)
        if ending != Ending.ObsClosed then pipeOf(open).foreach(_.close(code = forwarded, reason = reason))
        if ending != Ending.DataChannelClosed then linkOf(open).foreach(_.close(code = forwarded, reason = reason))
        onEnd()
        sessionLog.sessionEnded(session = sessionId.text)
        true

  private def tellFailed(reason: SessionFailure): Unit =
    sessionLog.refused(session = sessionId.text, reason = reason.productPrefix)
    reply(AgentMessage.SessionFailed(sessionId = sessionId, reason = reason))

  /** The length only. The frame text stays out of the log. */
  private def count(frame: String): Unit =
    sessionLog.countFrame(utf8Bytes = frame.getBytes(StandardCharsets.UTF_8).length.toLong)

  private def offer(queuedBytes: Long, frame: String, send: String => Unit): Unit =
    if OutboundBound.exceeds(queuedBytes = queuedBytes, frame = frame) then overflow()
    else send(frame)

  /** Closes both sides. Buffering the frame would grow without a reader, up to Uni's abort at 16 MiB (F19). */
  private def overflow(): Unit =
    val _ = end(ending = Ending.Stopped, code = AgentCloseCode.GoingAway, reason = OutboundBound.FullReason)

  private def guarded[A](body: => A): A = synchronized(body)

  private object ObsSide extends ObsFrameSink:
    def received(frame: String): Unit = guarded:
      phase match
        case Phase.Opening(pipe, early, earlyBytes) =>
          count(frame = frame)
          val next = earlyBytes + OutboundBound.byteLength(frame = frame)
          if next > OutboundBound.MaxQueuedBytes then overflow()
          else phase = Phase.Opening(pipe = pipe, early = early :+ frame, earlyBytes = next)
        case Phase.Bridging(_, link, _) =>
          count(frame       = frame)
          offer(queuedBytes = link.queuedBytes, frame = frame, send = link.send)
        case _: Phase.Ended => ()

    def closed(code: Int, reason: String): Unit = end(ending = Ending.ObsClosed, code = code, reason = reason): Unit

  private object DataSide extends GatewayFrameSink:
    def received(link: GatewayLink, frame: String): Unit = guarded:
      pipeOf(phase).foreach { pipe =>
        count(frame       = frame)
        offer(queuedBytes = pipe.queuedBytes, frame = frame, send = pipe.send)
      }

    // The data channel carries text only (SPEC 4.2 rule 6); 1008 because the JDK client cannot send 1003.
    def receivedBinary(link: GatewayLink): Unit =
      warn(s"session ${sessionId.text}: a binary frame on the data channel; closing the session")
      sessionLog.refused(session = sessionId.text, reason = "BinaryFrame")
      end(ending = Ending.Stopped, code = AgentCloseCode.Refused, reason = "text frames only"): Unit

    def closed(link: GatewayLink, code: Int, reason: String): Unit =
      end(ending = Ending.DataChannelClosed, code = code, reason = reason): Unit

private object BridgedSession:
  /** Who ended a session, which says which sides are still open. */
  private enum Ending:
    case ObsClosed, DataChannelClosed

    /** The agent closes whatever is open. */
    case Stopped

  private enum Phase:
    /** OBS is being opened, then the data channel. `early` holds the frames OBS sent meanwhile, counted in bytes. */
    case Opening(pipe: Option[ObsPipe], early: Vector[String], earlyBytes: Long)
    case Bridging(pipe: ObsPipe, link: GatewayLink, announced: Boolean)
    case Ended(ending: Ending, code: Int, reason: String)

  private def pipeOf(phase: Phase): Option[ObsPipe] = phase match
    case Phase.Opening(pipe, _, _)  => pipe
    case Phase.Bridging(pipe, _, _) => Some(pipe)
    case _: Phase.Ended             => None

  private def linkOf(phase: Phase): Option[GatewayLink] = phase match
    case Phase.Bridging(_, link, _)        => Some(link)
    case _: Phase.Opening | _: Phase.Ended => None

  private def announcedOf(phase: Phase): Boolean = phase match
    case Phase.Bridging(_, _, announced) => announced
    case _                               => false
