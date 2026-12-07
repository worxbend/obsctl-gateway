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
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.atomic.{AtomicLong, AtomicReference}
import scala.annotation.tailrec
import wvlet.uni.log.LogSupport

/** Pairs each identified client with a data channel from the agent (SPEC 4.2 rules 5–9, 4.3 rules 2–4). `OpenSession`
  * goes out on the control channel; the agent's data channel claims the session before its upgrade and attaches once
  * open; `SessionReady` then lets the client have its Identified. The relay may hear `SessionReady` before the data
  * socket has opened on its side, because the two travel on different sockets, so either order pairs the session. A
  * session not ready within `limits.session_open_timeout_ms`, or reported failed, closes its client with 1011 and is
  * cancelled at the agent.
  *
  * `SessionEnded` carries OBS's close code (SPEC 4.3 rule 9). It and the data channel's close are different sockets,
  * and the agent's send only queues, so the close can arrive first: the client then waits briefly for `SessionEnded`
  * and otherwise hears 1012. The same burst can also deliver `SessionEnded` before `ready` has returned, while the
  * handshake is still Opening and would turn an upstream close into 1011, or while the link is only claimed or
  * attached. A data-channel close in that window is kept as well: telling the client then would be 1011, and dropping
  * the entry would lose a `SessionEnded` still queued behind it. Once `ready` has returned, the client hears the kept
  * code, or 1012 when none arrived. A close this relay starts on the data channel, such as a binary frame, is not
  * OBS's code; the client hears 1011.
  *
  * Each change is one compare-and-set on the table. Its effects may send, and a send may block for the write timeout
  * (F19), so they run after it, on the thread that caused it, and never under a lock.
  */
final class AgentSessions(configuration: RelayConfigSource, random: SecureRandom, sessionLog: SessionLog)
    extends SessionOpener
    with ControlEvents
    with LogSupport:
  import AgentSessions.*

  private val control       = AtomicReference[Option[ControlChannel]](None)
  private val sessions      = AtomicReference[Map[SessionId, Entry]](Map.empty)
  private val waitTokens    = AtomicLong(0L)
  private val revokedClaims = AtomicReference(Map.empty[SessionId, ObsClose])

  def open(client: IdentifiedClient, session: ClientSession): UpstreamSession =
    val sessionId = SessionId.generate(random = random)
    control.get() match
      case None          => refuse(sessionId = sessionId, session = session, why = "the agent has no control channel")
      case Some(channel) =>
        session.adopt(sessionId = sessionId)
        val _ = sessions.updateAndGet(
          _.updated(
            sessionId,
            Entry(session = session, link = Link.Unclaimed, startedHere = false, obsClose = None),
          )
        )
        sessionLog.sessionOpened(session = sessionId.text)
        // Before the send: a send that never returns must not leave the client waiting on SessionReady (T1.11).
        expireLater(sessionId = sessionId)
        channel.send(message  =
          RelayMessage.OpenSession(
            sessionId          = sessionId,
            rpcVersion         = client.rpcVersion,
            eventSubscriptions = client.eventSubscriptions,
          )
        )
    TunnelUpstream(sessionId = sessionId)

  def greeted(channel: ControlChannel): Unit = control.set(Some(channel))

  def lost(channel: ControlChannel): Unit =
    val _ = control.updateAndGet(_.filterNot(_ == channel))

  def sessionReady(sessionId: SessionId, negotiatedRpcVersion: Int): Unit = transition(sessionId = sessionId) {
    case Some(entry @ Entry(_, Link.Claimed(_), _, _)) =>
      (Some(entry.copy(link = Link.Claimed(readyWith = Some(negotiatedRpcVersion)))), NoEffect)
    case Some(entry @ Entry(session, Link.Attached(channel), _, _)) =>
      (
        Some(entry.copy(link = Link.Paired(channel = channel))),
        () => readyInBackground(sessionId = sessionId, session = session, negotiatedRpcVersion = negotiatedRpcVersion),
      )
    case Some(entry @ Entry(session, Link.ClosedEarly, _, _)) =>
      (
        Some(entry.copy(link = Link.DataEnded)),
        () => readyInBackground(sessionId = sessionId, session = session, negotiatedRpcVersion = negotiatedRpcVersion),
      )
    case Some(Entry(session, Link.Unclaimed, _, _)) =>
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

  def sessionEnded(sessionId: SessionId, code: Option[Int], reason: String): Unit =
    val obsClose = closeFor(code = code, reason = reason)
    transition(sessionId = sessionId) {
      // `Identified` and `AwaitingEnd` exist only after `ready` has returned. Earlier, the handshake is still Opening.
      case Some(Entry(session, _: Link.Identified | _: Link.AwaitingEnd, _, _)) =>
        (None, () => session.upstreamClosed(code = obsClose.code, reason = obsClose.reason))
      case Some(entry @ Entry(_, _, _, None)) =>
        (Some(entry.copy(obsClose = Some(obsClose))), NoEffect)
      case Some(entry) =>
        (Some(entry), () => warn(s"ignored SessionEnded for session ${sessionId.text}, which already has one"))
      case None => (None, () => warn(s"ignored SessionEnded for session ${sessionId.text}, which is not open"))
    }

  /** Called before the data route's upgrade: only a session that waits for its channel can be claimed, and only once. */
  def claim(sessionId: SessionId): Boolean = update(sessionId = sessionId) {
    case Some(entry @ Entry(_, Link.Unclaimed, _, _)) => (Some(entry.copy(link = Link.Claimed(readyWith = None))), true)
    case other                                        => (other, false)
  }

  /** The claimed data channel is open. A session that ended since its claim has its channel closed. */
  def attach(sessionId: SessionId, channel: DataChannel): Unit = transition(sessionId = sessionId) {
    case Some(entry @ Entry(_, Link.Claimed(None), _, _)) =>
      (Some(entry.copy(link = Link.Attached(channel = channel))), NoEffect)
    case Some(entry @ Entry(session, Link.Claimed(Some(negotiatedRpcVersion)), _, _)) =>
      (
        Some(entry.copy(link = Link.Paired(channel = channel))),
        () => readyInBackground(sessionId = sessionId, session = session, negotiatedRpcVersion = negotiatedRpcVersion),
      )
    // Closed while only claimed. Cancelling this open would drop a close code that is still queued.
    case Some(entry @ Entry(_, Link.ClosedEarly, _, _)) => (Some(entry), NoEffect)
    case other => (other, () => closeAbsent(sessionId = sessionId, channel = channel))
  }

  /** A frame from OBS on the session's data channel. */
  def fromAgent(sessionId: SessionId, frame: String): Unit =
    sessions.get().get(sessionId).foreach { entry =>
      sessionLog.countFrame(utf8Bytes = AgentSessions.utf8Length(frame = frame))
      entry.session.deliver(frame     = frame)
    }

  /** Closes every open data channel with `code`, then forgets the sessions so that close is not read as OBS's.
    * A channel that already passed `claim` has no socket yet. It closes with the same code when it attaches. A
    * channel that was not claimed sees the usual cancel close.
    */
  def closeDataChannels(code: Int, reason: String): Unit =
    val dropped = sessions.getAndSet(Map.empty)
    dropped.keys.foreach(id => sessionLog.sessionEnded(session = id.text))
    rememberClaimed(dropped = dropped, code = code, reason = reason)
    dropped.values.flatMap(_.link.openChannel).foreach(_.close(code = code, reason = reason))

  /** The data socket does not exist at `claim`, so the close waits until `attach`. */
  private def rememberClaimed(dropped: Map[SessionId, Entry], code: Int, reason: String): Unit =
    val claimed = dropped.collect {
      case (sessionId, Entry(_, Link.Claimed(_), _, _)) => sessionId -> ObsClose(code = code, reason = reason)
    }
    if claimed.nonEmpty then revokedClaims.updateAndGet(_ ++ claimed): Unit

  private def closeAbsent(sessionId: SessionId, channel: DataChannel): Unit =
    val close = takeRevoked(sessionId = sessionId).getOrElse(ObsClose(code = NormalClosure, reason = CancelledReason))
    channel.close(code = close.code, reason = close.reason)

  @tailrec
  private def takeRevoked(sessionId: SessionId): Option[ObsClose] =
    val current = revokedClaims.get()
    current.get(sessionId) match
      case None            => None
      case found @ Some(_) =>
        if revokedClaims.compareAndSet(current, current - sessionId) then found
        else takeRevoked(sessionId = sessionId)

  /** The relay itself is closing this data channel. Its close code must not be forwarded as OBS's. */
  def closingLocally(sessionId: SessionId): Unit =
    val _ = update(sessionId = sessionId) {
      case Some(entry) => (Some(entry.copy(startedHere = true)), ())
      case None        => (None, ())
    }

  /** The session's data channel closed (SPEC 4.2 rule 8, 4.3 rule 9). */
  def dataClosed(sessionId: SessionId, code: Int, reason: String): Unit = transition(sessionId = sessionId) {
    case Some(Entry(session, _: Link.Identified | _: Link.Paired | _: Link.Claimed | _: Link.Attached, true, None)) =>
      (None, () => session.upstreamClosed(code = InternalError, reason = InternalReason))
    case Some(entry @ Entry(
          _,
          _: Link.Identified | _: Link.Paired | _: Link.AwaitingEnd | Link.DataEnded | Link.ClosedEarly,
          _,
          Some(_),
        )) =>
      (Some(entry), NoEffect)
    case Some(entry @ Entry(_, _: Link.Identified, false, None)) =>
      val token = waitTokens.incrementAndGet()
      (
        Some(entry.copy(link = Link.AwaitingEnd(token = token), startedHere = false)),
        () => closeUnlessEnded(sessionId = sessionId, token = token),
      )
    case Some(entry @ Entry(_, _: Link.Paired, false, None)) =>
      (Some(entry.copy(link = Link.DataEnded)), NoEffect)
    case Some(entry @ Entry(_, _: Link.AwaitingEnd | Link.DataEnded | Link.ClosedEarly, _, None)) =>
      (Some(entry), NoEffect)
    case Some(entry @ Entry(session, Link.Claimed(Some(version)), _, _)) =>
      (
        Some(entry.copy(link = Link.DataEnded)),
        () => readyInBackground(sessionId = sessionId, session = session, negotiatedRpcVersion = version),
      )
    case Some(entry @ Entry(_, Link.Claimed(None) | _: Link.Attached, _, _)) =>
      (Some(entry.copy(link = Link.ClosedEarly)), NoEffect)
    case Some(Entry(session, Link.Unclaimed, _, None)) =>
      (
        None,
        () =>
          session.upstreamClosed(code = code, reason = reason)
          cancelAtAgent(sessionId     = sessionId),
      )
    // An unclaimed session that already kept a code stays. A close for a session that is gone does nothing.
    case other => (other, NoEffect)
  }

  /** The client is gone or was closed: a paired session closes its data channel, an opening one is cancelled. */
  private def end(sessionId: SessionId): Unit = transition(sessionId = sessionId) {
    case Some(Entry(_, Link.Paired(channel), _, _)) =>
      (None, () => channel.close(code = NormalClosure, reason = ClientLeftReason))
    case Some(Entry(_, Link.Identified(channel), _, _)) =>
      (None, () => channel.close(code = NormalClosure, reason = ClientLeftReason))
    case Some(Entry(_, _: Link.AwaitingEnd | Link.DataEnded, _, _)) => (None, NoEffect)
    case Some(Entry(_, link, _, _)) => (None, () => cancel(sessionId = sessionId, link = link))
    case None                       => (None, NoEffect)
  }

  private def endOpening(sessionId: SessionId, why: String): Unit = transition(sessionId = sessionId) {
    case held @ Some(Entry(_, _: Link.Paired | _: Link.Identified | _: Link.AwaitingEnd | Link.DataEnded, _, _)) =>
      (held, NoEffect)
    case Some(Entry(session, link, _, _)) =>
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
  private def readyInBackground(sessionId: SessionId, session: ClientSession, negotiatedRpcVersion: Int): Unit =
    val _ = Thread.ofVirtual().start { () =>
      session.ready(negotiatedRpcVersion = negotiatedRpcVersion)
      deliverHeldClose(sessionId         = sessionId)
    }

  /** `ready` has returned, so the handshake can take an upstream close. A code kept from the opening window goes out
    * now; a data channel that closed meanwhile starts its wait for `SessionEnded`.
    */
  private def deliverHeldClose(sessionId: SessionId): Unit = transition(sessionId = sessionId) {
    case Some(Entry(session, _, _, Some(obsClose))) =>
      (None, () => session.upstreamClosed(code = obsClose.code, reason = obsClose.reason))
    case Some(entry @ Entry(_, Link.Paired(channel), _, None)) =>
      (Some(entry.copy(link = Link.Identified(channel = channel))), NoEffect)
    case Some(entry @ Entry(_, Link.DataEnded, _, None)) =>
      val token = waitTokens.incrementAndGet()
      (
        Some(entry.copy(link = Link.AwaitingEnd(token = token))),
        () => closeUnlessEnded(sessionId = sessionId, token = token),
      )
    case other => (other, NoEffect)
  }

  private def expireLater(sessionId: SessionId): Unit =
    val timeout = configuration.current.limits.sessionOpenTimeout
    val _       = Thread.ofVirtual().start { () =>
      Thread.sleep(timeout)
      endOpening(sessionId = sessionId, why = s"no SessionReady within ${timeout.toMillis} ms")
    }

  private def closeUnlessEnded(sessionId: SessionId, token: Long): Unit =
    val _ = Thread.ofVirtual().start { () =>
      Thread.sleep(SessionEndedGraceMillis)
      transition(sessionId = sessionId) {
        case Some(Entry(session, Link.AwaitingEnd(waiting), _, obsClose)) if waiting == token =>
          val close = obsClose.getOrElse(ObsClose(code = ServiceRestart, reason = ConnectionLost))
          (None, () => session.upstreamClosed(code = close.code, reason = close.reason))
        case other => (other, NoEffect)
      }
    }

  private def transition(sessionId: SessionId)(change: Option[Entry] => (Option[Entry], Effect)): Unit =
    val effect = update(sessionId = sessionId)(change = change)
    effect()

  @tailrec
  private def update[A](sessionId: SessionId)(change: Option[Entry] => (Option[Entry], A)): A =
    val before           = sessions.get()
    val (entry, outcome) = change(before.get(sessionId))
    val after            = entry.fold(before - sessionId)(next => before.updated(sessionId, next))
    val removed          = before.contains(sessionId) && entry.isEmpty
    if sessions.compareAndSet(before, after) then
      if removed then sessionLog.sessionEnded(session = sessionId.text)
      outcome
    else update(sessionId = sessionId)(change = change)

  final private class TunnelUpstream(val sessionId: SessionId) extends UpstreamSession:
    /** A frame for a session that is no longer paired is dropped: its data channel closed meanwhile. */
    def send(frame: String): Unit =
      val channel = sessions.get().get(sessionId).map(_.link) match
        case Some(Link.Paired(open))     => Some(open)
        case Some(Link.Identified(open)) => Some(open)
        case Some(
              Link.Unclaimed | Link.Claimed(_) | Link.Attached(_) | Link.AwaitingEnd(_) | Link.DataEnded |
              Link.ClosedEarly
            ) | None =>
          None
      channel.foreach { open =>
        open.send(frame                 = frame)
        sessionLog.countFrame(utf8Bytes = AgentSessions.utf8Length(frame = frame))
      }

    def close(): Unit = end(sessionId = sessionId)

object AgentSessions:
  private type Effect = () => Unit
  private val NoEffect: Effect = () => ()

  private val NormalClosure    = 1000
  private val InternalError    = 1011
  private val ServiceRestart   = 1012
  private val CancelledReason  = "the session was cancelled"
  private val ClientLeftReason = "the client left"
  private val InternalReason   = "the session failed"
  private val ConnectionLost   = "the OBS connection was lost"

  // Long enough for a queued `SessionEnded` to arrive on loopback, and well under the 5 s of S4. Only a data channel
  // that closed with no `SessionEnded` yet pays it.
  private val SessionEndedGraceMillis = 1000L

  private val UnsendableCloseCodes = Set(1005, 1006, 1015)

  private def utf8Length(frame: String): Long =
    frame.getBytes(StandardCharsets.UTF_8).length.toLong

  private def closeFor(code: Option[Int], reason: String): ObsClose = code match
    case Some(value) if !UnsendableCloseCodes.contains(value) => ObsClose(code = value, reason = reason)
    case _ => ObsClose(code = ServiceRestart, reason = ConnectionLost)

  final private case class ObsClose(code: Int, reason: String)

  final private case class Entry(session: ClientSession, link: Link, startedHere: Boolean, obsClose: Option[ObsClose])

  /** How far the session's data channel has come. */
  private enum Link:
    /** `OpenSession` is out; no data channel has claimed the session. */
    case Unclaimed

    /** A data channel passed the route's filter and is being upgraded; `SessionReady` may have come meanwhile. */
    case Claimed(readyWith: Option[Int])

    /** The data channel is open; `SessionReady` has not come. */
    case Attached(channel: DataChannel)

    /** The data channel is open and `SessionReady` has come. `ready` may still be running. */
    case Paired(channel: DataChannel)

    /** `ready` has returned. An upstream close now reaches the client with its own code. */
    case Identified(channel: DataChannel)

    /** The data channel closed before `SessionReady` was applied. The client hears the outcome once `ready` returns. */
    case ClosedEarly

    /** The data channel closed after `SessionReady` and before `ready` returned, so the client must not hear it yet. */
    case DataEnded

    /** The data channel closed after `ready` returned; `token` names the wait for `SessionEnded`. */
    case AwaitingEnd(token: Long)

    def openChannel: Option[DataChannel] = this match
      case Attached(channel)                                                 => Some(channel)
      case Paired(channel)                                                   => Some(channel)
      case Identified(channel)                                               => Some(channel)
      case Unclaimed | Claimed(_) | ClosedEarly | DataEnded | AwaitingEnd(_) => None
