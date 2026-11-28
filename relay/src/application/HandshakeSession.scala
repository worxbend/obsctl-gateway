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
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import wvlet.uni.log.LogSupport

/** Runs one client's `ClientHandshake` against its socket and its upstream session. Events arrive on the socket's
  * thread and on the opener's, so each step is applied by compare-and-set and its actions run after it.
  */
final class HandshakeSession private (
  initial:    ClientHandshake,
  connection: ClientConnection,
  opener:     SessionOpener,
  caller:     String,
) extends ClientSession
    with LogSupport:
  private val state    = AtomicReference[ClientHandshake](initial)
  private val upstream = AtomicReference[Option[UpstreamSession]](None)

  def received(frame: String): Unit = advance(event = HandshakeEvent.Received(frame = frame))

  def receivedBinary(): Unit = advance(event = HandshakeEvent.ReceivedBinary)

  def disconnected(): Unit = advance(event = HandshakeEvent.Disconnected)

  def ready(negotiatedRpcVersion: Int): Unit =
    advance(event = HandshakeEvent.UpstreamReady(negotiatedRpcVersion = negotiatedRpcVersion))

  def failed(): Unit = advance(event = HandshakeEvent.OpenFailed)

  @tailrec
  private def advance(event: HandshakeEvent): Unit =
    val before = state.get()
    val step   = before.on(event = event)
    if state.compareAndSet(before, step.next) then perform(actions = step.actions)
    else advance(event                                             = event)

  private def perform(actions: List[HandshakeAction]): Unit = actions.foreach {
    case HandshakeAction.Send(frame)    => connection.send(frame = frame)
    case HandshakeAction.Open(client)   => upstream.set(Some(opener.open(client = client, session = this)))
    case HandshakeAction.Forward(frame) => relayed.send(frame = frame)
    case HandshakeAction.Close(error)   => close(error = error)
    case HandshakeAction.EndUpstream    => upstream.getAndSet(None).foreach(_.close())
  }

  // `ready` comes only after `open` returned (SessionOpener), so a relaying session always has its upstream.
  private def relayed: UpstreamSession =
    upstream.get().getOrElse(throw IllegalStateException("a relaying client session has no upstream session"))

  private def close(error: HandshakeError): Unit =
    info(s"closing the client session of $caller with ${error.closeCode}: ${error.reason}")
    connection.close(code = error.closeCode, reason = error.reason)

object HandshakeSession:
  /** Applies the first step, which sends Hello. `caller` names the client in logs: its address, never a secret. */
  def begin(
    start:      ClientHandshake.Step,
    connection: ClientConnection,
    opener:     SessionOpener,
    caller:     String,
  ): HandshakeSession =
    val session = new HandshakeSession(initial = start.next, connection = connection, opener = opener, caller = caller)
    session.perform(actions = start.actions)
    session
