package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.protocol.tunnel.{RelayMessage, SessionFailure, SessionId}
import com.worxbend.obsctl.relay.domain.{
  ClientSession,
  ControlChannel,
  ControlEvents,
  DataChannel,
  IdentifiedClient,
  RelayConfigSource,
  SessionOpener,
  UpstreamSession,
}
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import wvlet.uni.log.LogSupport

/** Pairs each identified client with a data channel from the agent (SPEC 4.2 rules 5–9, 4.3 rules 2–4). `OpenSession`
  * goes out on the control channel; the agent's data channel claims the session before its upgrade and attaches once
  * open; `SessionReady` then lets the client have its Identified. The relay may hear `SessionReady` before the data
  * socket has opened on its side, because the two travel on different sockets, so either order pairs the session. A
  * session not ready within `limits.session_open_timeout_ms`, or reported failed, closes its client with 1011 and is
  * cancelled at the agent.
  *
  * Each change is one compare-and-set on the table. Its effects may send, and a send may block for the write timeout
  * (F19), so they run after it, on the thread that caused it, and never under a lock.
  */
final class AgentSessions(configuration: RelayConfigSource, random: SecureRandom)
    extends SessionOpener
    with ControlEvents
    with LogSupport:
  import AgentSessions.*

  private val control  = AtomicReference[Option[ControlChannel]](None)
  private val sessions = AtomicReference[Map[SessionId, Entry]](Map.empty)

  def open(client: IdentifiedClient, session: ClientSession): UpstreamSession =
    val sessionId = SessionId.generate(random = random)
    (eventMask(client = client), control.get()) match
      case (Left(problem), _) => refuse(sessionId = sessionId, session = session, why = problem)
      case (_, None) => refuse(sessionId = sessionId, session = session, why = "the agent has no control channel")
      case (Right(mask), Some(channel)) =>
        val _ = sessions.updateAndGet(_.updated(sessionId, Entry(session = session, link = Link.Unclaimed)))
        channel.send(
          message =
            RelayMessage.OpenSession(sessionId = sessionId, rpcVersion = client.rpcVersion, eventSubscriptions = mask)
        )
        expireLater(sessionId = sessionId)
    TunnelUpstream(sessionId = sessionId)

  def greeted(channel: ControlChannel): Unit = control.set(Some(channel))

  def lost(channel: ControlChannel): Unit =
    val _ = control.updateAndGet(_.filterNot(_ == channel))

  def sessionReady(sessionId: SessionId, negotiatedRpcVersion: Int): Unit = transition(sessionId = sessionId) {
    case Some(Entry(session, Link.Claimed(_))) =>
      (Some(Entry(session = session, link = Link.Claimed(readyWith = Some(negotiatedRpcVersion)))), NoEffect)
    case Some(Entry(session, Link.Attached(channel))) =>
      (
        Some(Entry(session = session, link = Link.Paired(channel = channel))),
        () => readyInBackground(session = session, negotiatedRpcVersion = negotiatedRpcVersion),
      )
    case Some(Entry(session, Link.Unclaimed)) =>
      (
        None,
        () =>
          fail(
            sessionId = sessionId,
            session   = session,
            link      = Link.Unclaimed,
            why       = "SessionReady came before its data channel",
          ),
      )
    case other => (other, () => warn(s"ignored SessionReady for session ${sessionId.text}, which is not opening"))
  }

  def sessionFailed(sessionId: SessionId, reason: SessionFailure): Unit =
    endOpening(sessionId = sessionId, why = s"the agent reports $reason")

  /** Called before the data route's upgrade: only a session that waits for its channel can be claimed, and only once. */
  def claim(sessionId: SessionId): Boolean = update(sessionId = sessionId) {
    case Some(entry @ Entry(_, Link.Unclaimed)) => (Some(entry.copy(link = Link.Claimed(readyWith = None))), true)
    case other                                  => (other, false)
  }

  /** The claimed data channel is open. A session that ended since its claim has its channel closed. */
  def attach(sessionId: SessionId, channel: DataChannel): Unit = transition(sessionId = sessionId) {
    case Some(Entry(session, Link.Claimed(None))) =>
      (Some(Entry(session = session, link = Link.Attached(channel = channel))), NoEffect)
    case Some(Entry(session, Link.Claimed(Some(negotiatedRpcVersion)))) =>
      (
        Some(Entry(session = session, link = Link.Paired(channel = channel))),
        () => readyInBackground(session = session, negotiatedRpcVersion = negotiatedRpcVersion),
      )
    case other => (other, () => channel.close(code = NormalClosure, reason = CancelledReason))
  }

  /** A frame from OBS on the session's data channel. */
  def fromAgent(sessionId: SessionId, frame: String): Unit =
    sessions.get().get(sessionId).foreach(_.session.deliver(frame = frame))

  /** The session's data channel closed: its client is closed too (SPEC 4.2 rule 8). */
  def dataClosed(sessionId: SessionId, code: Int, reason: String): Unit = transition(sessionId = sessionId) {
    case Some(Entry(session, Link.Paired(_))) => (None, () => session.upstreamClosed(code = code, reason = reason))
    case Some(Entry(session, _))              =>
      (
        None,
        () =>
          session.upstreamClosed(code = code, reason = reason)
          cancelAtAgent(sessionId     = sessionId),
      )
    case None => (None, NoEffect)
  }

  /** The client is gone or was closed: a paired session closes its data channel, an opening one is cancelled. */
  private def end(sessionId: SessionId): Unit = transition(sessionId = sessionId) {
    case Some(Entry(_, Link.Paired(channel))) =>
      (None, () => channel.close(code = NormalClosure, reason = ClientLeftReason))
    case Some(Entry(_, link)) => (None, () => cancel(sessionId = sessionId, link = link))
    case None                 => (None, NoEffect)
  }

  private def endOpening(sessionId: SessionId, why: String): Unit = transition(sessionId = sessionId) {
    case paired @ Some(Entry(_, Link.Paired(_))) => (paired, NoEffect)
    case Some(Entry(session, link))              =>
      (None, () => fail(sessionId = sessionId, session = session, link = link, why = why))
    case None => (None, NoEffect)
  }

  private def refuse(sessionId: SessionId, session: ClientSession, why: String): Unit =
    warn(s"cannot open session ${sessionId.text}: $why")
    session.failed()

  private def fail(sessionId: SessionId, session: ClientSession, link: Link, why: String): Unit =
    warn(s"session ${sessionId.text} failed: $why")
    session.failed()
    cancel(sessionId = sessionId, link = link)

  private def cancel(sessionId: SessionId, link: Link): Unit =
    cancelAtAgent(sessionId = sessionId)
    link.openChannel.foreach(_.close(code = NormalClosure, reason = CancelledReason))

  private def cancelAtAgent(sessionId: SessionId): Unit =
    control.get().foreach(_.send(message = RelayMessage.CancelSession(sessionId = sessionId)))

  // `ready` sends Identified and the held frames to the client, which may block (F19); the control channel's thread,
  // which serves every session, must not wait for one client.
  private def readyInBackground(session: ClientSession, negotiatedRpcVersion: Int): Unit =
    val _ = Thread.ofVirtual().start(() => session.ready(negotiatedRpcVersion = negotiatedRpcVersion))

  private def expireLater(sessionId: SessionId): Unit =
    val timeout = configuration.current.limits.sessionOpenTimeout
    val _       = Thread.ofVirtual().start { () =>
      Thread.sleep(timeout)
      endOpening(sessionId = sessionId, why = s"no SessionReady within ${timeout.toMillis} ms")
    }

  private def transition(sessionId: SessionId)(change: Option[Entry] => (Option[Entry], Effect)): Unit =
    val effect = update(sessionId = sessionId)(change = change)
    effect()

  @tailrec
  private def update[A](sessionId: SessionId)(change: Option[Entry] => (Option[Entry], A)): A =
    val before           = sessions.get()
    val (entry, outcome) = change(before.get(sessionId))
    val after            = entry.fold(before - sessionId)(next => before.updated(sessionId, next))
    if sessions.compareAndSet(before, after) then outcome else update(sessionId = sessionId)(change = change)

  final private class TunnelUpstream(sessionId: SessionId) extends UpstreamSession:
    /** A frame for a session that is no longer paired is dropped: its data channel closed meanwhile. */
    def send(frame: String): Unit = sessions.get().get(sessionId).map(_.link) match
      case Some(Link.Paired(channel))                                       => channel.send(frame = frame)
      case Some(Link.Unclaimed | Link.Claimed(_) | Link.Attached(_)) | None => ()

    def close(): Unit = end(sessionId = sessionId)

object AgentSessions:
  private type Effect = () => Unit
  private val NoEffect: Effect = () => ()

  private val NormalClosure    = 1000
  private val CancelledReason  = "the session was cancelled"
  private val ClientLeftReason = "the client left"

  /** The tunnel protocol carries `eventSubscriptions` as a 32-bit integer; every subscription OBS defines fits. */
  private def eventMask(client: IdentifiedClient): Either[String, Option[Int]] = client.eventSubscriptions match
    case Some(mask) if !mask.isValidInt => Left(s"eventSubscriptions $mask does not fit the tunnel protocol")
    case other                          => Right(other.map(_.toInt))

  final private case class Entry(session: ClientSession, link: Link)

  /** How far the session's data channel has come. */
  private enum Link:
    /** `OpenSession` is out; no data channel has claimed the session. */
    case Unclaimed

    /** A data channel passed the route's filter and is being upgraded; `SessionReady` may have come meanwhile. */
    case Claimed(readyWith: Option[Int])

    /** The data channel is open; `SessionReady` has not come. */
    case Attached(channel: DataChannel)

    /** The data channel is open and the client has been told it is ready. */
    case Paired(channel: DataChannel)

    def openChannel: Option[DataChannel] = this match
      case Attached(channel)      => Some(channel)
      case Paired(channel)        => Some(channel)
      case Unclaimed | Claimed(_) => None
