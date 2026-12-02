package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.relay.domain.{
  ClientConnection,
  ClientHandshake,
  ClientSession,
  HandshakeAction,
  HandshakeError,
  HandshakeEvent,
  SessionOpener,
  UpstreamSession,
}
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import wvlet.uni.log.LogSupport

/** Runs one client's `ClientHandshake` against its socket and its upstream session. Events arrive on the socket's
  * thread and on the opener's, so each step is applied by compare-and-set and its actions run after it, on the thread
  * that caused it. No lock is held while a frame is sent, because a send may block for the write timeout (F19).
  */
final class HandshakeSession private (
  initial:         ClientHandshake,
  connection:      ClientConnection,
  opener:          SessionOpener,
  caller:          String,
  identifyTimeout: Duration,
) extends ClientSession
    with LogSupport:
  private val state            = AtomicReference[ClientHandshake](initial)
  private val upstream         = AtomicReference[Option[UpstreamSession]](None)
  private val identifyDeadline = System.nanoTime() + identifyTimeout.toNanos
  private val identifyWatch    = AtomicReference(IdentifyWatch.Pending)

  def received(frame: String): Unit = onSocket(event = HandshakeEvent.Received(frame = frame))

  def receivedBinary(): Unit = onSocket(event = HandshakeEvent.ReceivedBinary)

  def disconnected(): Unit = onSocket(event = HandshakeEvent.Disconnected)

  def ready(negotiatedRpcVersion: Int): Unit =
    advance(event = HandshakeEvent.UpstreamReady(negotiatedRpcVersion = negotiatedRpcVersion))

  def failed(): Unit = advance(event = HandshakeEvent.OpenFailed)

  def deliver(frame: String): Unit = advance(event = HandshakeEvent.UpstreamFrame(frame = frame))

  def upstreamClosed(code: Int, reason: String): Unit =
    advance(event = HandshakeEvent.UpstreamClosed(code = code, reason = reason))

  /** The first socket event and the identify timer share one decision, so a frame after the deadline cannot be applied. */
  private def onSocket(event: HandshakeEvent): Unit =
    if settleIdentify() == IdentifyWatch.Live then advance(event = event)

  @tailrec
  private def settleIdentify(): IdentifyWatch = identifyWatch.get() match
    case done @ (IdentifyWatch.Live | IdentifyWatch.Dead) => done
    case IdentifyWatch.Deciding                           =>
      Thread.onSpinWait()
      settleIdentify()
    case IdentifyWatch.Pending =>
      if identifyWatch.compareAndSet(IdentifyWatch.Pending, IdentifyWatch.Deciding) then finishIdentifyWait()
      else settleIdentify()

  private def finishIdentifyWait(): IdentifyWatch =
    val outcome = if System.nanoTime() >= identifyDeadline then IdentifyWatch.Dead else IdentifyWatch.Live
    identifyWatch.set(outcome)
    if outcome == IdentifyWatch.Dead then advance(event = HandshakeEvent.IdentifyTimeout)
    outcome

  private def armIdentifyTimeout(): Unit =
    val _ = Thread.ofVirtual().start { () =>
      val remaining = identifyDeadline - System.nanoTime()
      if remaining > 0 then Thread.sleep(Duration.ofNanos(remaining))
      if identifyWatch.compareAndSet(IdentifyWatch.Pending, IdentifyWatch.Deciding) then
        identifyWatch.set(IdentifyWatch.Dead)
        advance(event = HandshakeEvent.IdentifyTimeout)
    }

  private def advance(event: HandshakeEvent): Unit = perform(actions = step(event = event))

  @tailrec
  private def step(event: HandshakeEvent): List[HandshakeAction] =
    val before = state.get()
    val next   = before.on(event = event)
    if state.compareAndSet(before, next.next) then next.actions else step(event = event)

  // `Release` is always the last action of its step, so the loop stays flat however long OBS keeps sending.
  @tailrec
  private def perform(actions: List[HandshakeAction]): Unit = actions match
    case Nil                             => ()
    case HandshakeAction.Release :: rest => perform(actions = rest ++ step(event = HandshakeEvent.Released))
    case action :: rest                  =>
      carryOut(action = action)
      perform(actions = rest)

  private def carryOut(action: HandshakeAction): Unit = action match
    case HandshakeAction.Send(frame)             => connection.send(frame = frame)
    case HandshakeAction.Deliver(frame)          => connection.send(frame = frame)
    case HandshakeAction.Open(client)            => attach(opened = opener.open(client = client, session = this))
    case HandshakeAction.Forward(frame)          => relayed.send(frame = frame)
    case HandshakeAction.Close(error)            => close(error = error)
    case HandshakeAction.CloseWith(code, reason) => closeLikeUpstream(code = code, reason = reason)
    case HandshakeAction.EndUpstream             => endUpstream()
    case HandshakeAction.Release                 => ()

  /** A session that closed while its upstream was being opened ends that upstream here, since `EndUpstream` found none.
    * Whichever of this and `EndUpstream` runs second sees the other's write, so the upstream is closed exactly once.
    */
  private def attach(opened: UpstreamSession): Unit =
    upstream.set(Some(opened))
    if state.get() == ClientHandshake.Closed then endUpstream()

  private def endUpstream(): Unit = upstream.getAndSet(None).foreach(_.close())

  // Client frames are forwarded on the client's socket thread, the thread that ran `Open` to its end before reading the
  // next frame; only `EndUpstream` takes the upstream away, and it leaves the session closed.
  private def relayed: UpstreamSession =
    upstream.get().getOrElse(throw IllegalStateException("a relaying client session has no upstream session"))

  private def close(error: HandshakeError): Unit =
    info(s"closing the client session of $caller with ${error.closeCode}: ${error.reason}")
    connection.close(code = error.closeCode, reason = error.reason)

  private def closeLikeUpstream(code: Int, reason: String): Unit =
    info(s"the upstream of $caller closed with $code; closing the client")
    connection.close(code = code, reason = reason)

  private enum IdentifyWatch:
    case Pending, Deciding, Live, Dead

object HandshakeSession:
  /** Applies the first step, which sends Hello. `caller` names the client in logs: its address, never a secret. The
    * identify timer starts with the socket, before Hello is sent, so a send that blocks still expires (SPEC 4.2 rule 4).
    */
  def begin(
    start:           ClientHandshake.Step,
    connection:      ClientConnection,
    opener:          SessionOpener,
    caller:          String,
    identifyTimeout: Duration,
  ): HandshakeSession =
    val session = new HandshakeSession(
      initial         = start.next,
      connection      = connection,
      opener          = opener,
      caller          = caller,
      identifyTimeout = identifyTimeout,
    )
    session.armIdentifyTimeout()
    session.perform(actions = start.actions)
    session
