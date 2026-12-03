package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.domain.{AgentCloseCode, ObsFrameSink}
import com.worxbend.obsctl.protocol.tunnel.SessionFailure
import java.util.concurrent.{CompletableFuture, TimeoutException, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.concurrent.duration.FiniteDuration
import wvlet.uni.http.{WebSocketContext, WebSocketHandler}

/** One WebSocket to OBS: the handshake until its result, then frames to `sink`. Uni calls the handler on the
  * connection's own thread; `await`, `send` and `close` run on the caller's, which Uni allows (T0.5 d). The result is
  * set once: whichever of handshake, close, connect failure or timeout comes first wins.
  */
final private[adapter] class ObsSocket[A](firstStep: String => HandshakeStep[A], sink: ObsFrameSink)
    extends WebSocketHandler:
  import ObsSocket.*

  private val result      = CompletableFuture[Either[SessionFailure, A]]()
  private val context     = AtomicReference[Option[WebSocketContext]](None)
  private val nextStep    = AtomicReference[String => HandshakeStep[A]](firstStep)
  private val established = AtomicBoolean(false)
  private val reported    = AtomicBoolean(false)

  /** No WebSocket by the deadline means OBS is unreachable; an open one that never identified timed out. */
  def await(timeout: FiniteDuration): Either[SessionFailure, A] =
    try result.get(timeout.toMillis, TimeUnit.MILLISECONDS)
    catch
      case _: TimeoutException =>
        fail(failure = context.get().fold(SessionFailure.ObsUnreachable)(_ => SessionFailure.Timeout))
        result.join()

  def connectFailed(): Unit = fail(failure = SessionFailure.ObsUnreachable)

  def send(frame: String): Unit = context.get().foreach(_.send(frame))

  def queuedBytes: Long = context.get().map(ClientQueue.queuedBytes).getOrElse(0L)

  def close(code: Int, reason: String): Unit =
    report(code = code, reason = reason)
    context.get().foreach(_.close(code, reason))

  override def onOpen(ctx: WebSocketContext): Unit =
    context.set(Some(ctx))
    // The deadline may have passed while connecting; nobody will use this connection.
    if result.isDone && !established.get() then ctx.close(NormalClosure, Abandoned)

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    if established.get() then sink.received(frame = message)
    else
      nextStep.get()(message) match
        case HandshakeStep.Answer(frame, next) =>
          nextStep.set(next)
          ctx.send(frame)
        case HandshakeStep.Done(value) =>
          if result.complete(Right(value)) then established.set(true)
        case HandshakeStep.Failed(failure) => fail(failure = failure)

  override def onBinaryMessage(ctx: WebSocketContext, message: Array[Byte]): Unit =
    // 1008, not 1003: the JDK client cannot send 1003.
    if established.get() then close(code = AgentCloseCode.Refused, reason = "text frames only")
    else fail(failure                    = SessionFailure.ObsRejected)

  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
    if established.get() then report(code = statusCode, reason = reason)
    else fail(failure                     = ObsClientHandshake.failureOnClose(code = statusCode))

  /** Completes first, then reads the context, so a connection that opens concurrently is closed here or in `onOpen`. */
  private def fail(failure: SessionFailure): Unit =
    if result.complete(Left(failure)) then context.get().foreach(_.close(NormalClosure, Abandoned))

  private def report(code: Int, reason: String): Unit =
    if reported.compareAndSet(false, true) then sink.closed(code = code, reason = reason)

private object ObsSocket:
  private val NormalClosure = 1000
  private val Abandoned     = "handshake ended"
