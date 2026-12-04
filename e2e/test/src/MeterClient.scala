package com.worxbend.obsctl.e2e

import com.worxbend.obs.websocket.client.protocol.{JsonObject, JsonValue, Protocol, WireMessage}
import com.worxbend.obs.websocket.client.protocol.enums.WebSocketOpCode
import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, Identify, ObsAuthentication}
import java.util.concurrent.{CompletableFuture, ConcurrentHashMap, TimeoutException, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong, AtomicReference}
import scala.util.control.NonFatal
import wvlet.uni.http.{Http, WebSocketContext, WebSocketHandler}

/** One obs-websocket client on a plain socket. It times the handshake and a `GetVersion` round trip, and counts events.
  * Frame text is never logged: Hello carries a challenge, and Identify carries the response that proves the password.
  */
final private[e2e] class MeterClient private (
  password:         Sensitive[String],
  subscriptions:    Long,
  connectStartedAt: Long,
) extends WebSocketHandler:
  private val socket         = AtomicReference[Option[WebSocketContext]](None)
  private val openedAt       = AtomicLong(0L)
  private val helloAt        = AtomicLong(0L)
  private val identifySentAt = AtomicLong(0L)
  private val identifiedAt   = AtomicLong(0L)
  private val events         = AtomicLong(0L)
  private val requestIds     = AtomicInteger(0)
  private val stopping       = AtomicBoolean(false)
  private val dropped        = AtomicBoolean(false)
  private val handshake      = CompletableFuture[Either[String, Unit]]()
  private val inflight       = ConcurrentHashMap[String, MeterClient.Pending]()

  def helloMillis: Double =
    val hello   = helloAt.get()
    val opened  = openedAt.get()
    val elapsed =
      if opened != 0L && hello >= opened then hello - opened
      else hello - connectStartedAt
    elapsed.toDouble / MeterClient.NanosPerMilli

  def identifiedMillis: Double = (identifiedAt.get() - identifySentAt.get()).toDouble / MeterClient.NanosPerMilli

  def receivedEvents: Long = events.get()

  def wasDropped: Boolean = dropped.get()

  def roundTrip(): Either[String, Long] =
    if wasDropped then Left("session closed")
    else
      socket.get() match
        case None      => Left("the session has no socket")
        case Some(ctx) => sendRoundTrip(ctx = ctx)

  def finish(): Unit =
    if stopping.compareAndSet(false, true) then
      socket.get().foreach(_.close(MeterClient.NormalClosure, "done"))
      failPending()

  def awaitReady(): Either[String, Unit] =
    try handshake.get(MeterClient.HandshakeTimeoutMillis, TimeUnit.MILLISECONDS)
    catch case _: TimeoutException => Left(s"no Identified within ${MeterClient.HandshakeTimeoutMillis} ms")

  override def onOpen(ctx: WebSocketContext): Unit =
    openedAt.compareAndSet(0L, System.nanoTime()): Unit
    socket.set(Some(ctx))

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    socket.set(Some(ctx))
    try dispatch(ctx = ctx, message = message)
    catch case NonFatal(_) => failHandshake(problem = "unreadable frame")

  override def onClose(ctx: WebSocketContext): Unit = noteClosed()

  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit = noteClosed()

  override def onError(ctx: WebSocketContext, error: Throwable): Unit = noteClosed()

  private def dispatch(ctx: WebSocketContext, message: String): Unit =
    Protocol.decode(text = message) match
      case Left(_) =>
        if identifiedAt.get() == 0L then failHandshake(problem = "unreadable frame")
      case Right(frame) =>
        frame.op match
          case MeterClient.HelloOp      => onHello(ctx = ctx, message = message)
          case MeterClient.IdentifiedOp => onIdentified()
          case MeterClient.EventOp      => events.incrementAndGet(): Unit
          case MeterClient.ResponseOp   => onResponse(data = frame.data)
          case _                        => ()

  private def onHello(ctx: WebSocketContext, message: String): Unit =
    if helloAt.compareAndSet(0L, System.nanoTime()) then
      HandshakeCodec.decodeHello(text = message) match
        case Left(_)      => failHandshake(problem = "Hello could not be read")
        case Right(hello) =>
          val proof = hello.authentication.map: parameters =>
            ObsAuthentication.respond(password = password, parameters = parameters)
          val frame = HandshakeCodec.encodeIdentify(
            identify = Identify(
              rpcVersion         = hello.rpcVersion,
              authentication     = proof,
              eventSubscriptions = Some(subscriptions),
            )
          )
          identifySentAt.set(System.nanoTime())
          ctx.send(frame)

  private def onIdentified(): Unit =
    if identifiedAt.compareAndSet(0L, System.nanoTime()) then handshake.complete(Right(())): Unit

  private def onResponse(data: JsonObject): Unit =
    requestId(data = data).foreach { id =>
      Option(inflight.remove(id)).foreach { pending =>
        val elapsed = System.nanoTime() - pending.startedAt
        val outcome = if succeeded(data = data) then Right(elapsed) else Left("request failed")
        pending.done.complete(outcome): Unit
      }
    }

  private def requestId(data: JsonObject): Option[String] =
    data.fields.get("requestId") match
      case Some(JsonValue.Str(id)) => Some(id)
      case _                       => None

  private def succeeded(data: JsonObject): Boolean =
    data.fields.get("requestStatus") match
      case Some(status: JsonObject) =>
        status.fields.get("result") match
          case Some(JsonValue.Bool(ok)) => ok
          case _                        => false
      case _ => false

  private def sendRoundTrip(ctx: WebSocketContext): Either[String, Long] =
    val id      = requestIds.incrementAndGet().toString
    val pending = MeterClient.Pending(startedAt = System.nanoTime(), done = CompletableFuture())
    inflight.put(id, pending): Unit
    try
      ctx.send(versionRequest(requestId = id))
      pending.done.get(MeterClient.RoundTripTimeoutMillis, TimeUnit.MILLISECONDS)
    catch
      case _: TimeoutException =>
        inflight.remove(id): Unit
        Left(s"no response within ${MeterClient.RoundTripTimeoutMillis} ms")
      case NonFatal(error) =>
        inflight.remove(id): Unit
        Left(describe(error = error))

  private def versionRequest(requestId: String): String =
    Protocol.encode(
      message = WireMessage(
        op   = MeterClient.RequestOp,
        data = JsonObject(fields =
          Map(
            "requestType" -> JsonValue.Str(value = "GetVersion"),
            "requestId"   -> JsonValue.Str(value = requestId),
          )
        ),
      )
    )

  private def noteClosed(): Unit =
    if !stopping.get() then dropped.set(true)
    failHandshake(problem = "session closed before Identified")
    failPending()

  private def failHandshake(problem: String): Unit = handshake.complete(Left(problem)): Unit

  private def failPending(): Unit =
    inflight.forEach((_, pending) => pending.done.complete(Left("session closed")): Unit)
    inflight.clear()

  private def describe(error: Throwable): String =
    val text = Option(error.getMessage).getOrElse(error.getClass.getSimpleName)
    if text.contains(password.reveal) then error.getClass.getSimpleName else text

private[e2e] object MeterClient:
  private val HelloOp      = WebSocketOpCode.Hello.value.toInt
  private val IdentifiedOp = WebSocketOpCode.Identified.value.toInt
  private val EventOp      = WebSocketOpCode.Event.value.toInt
  private val RequestOp    = WebSocketOpCode.Request.value.toInt
  private val ResponseOp   = WebSocketOpCode.RequestResponse.value.toInt

  private val NormalClosure          = 1000
  private val HandshakeTimeoutMillis = 10000L
  private val RoundTripTimeoutMillis = 5000L
  private val NanosPerMilli          = 1_000_000.0

  final private class Pending(val startedAt: Long, val done: CompletableFuture[Either[String, Long]])

  def open(url: String, password: Sensitive[String], subscriptions: Long): Either[String, MeterClient] =
    val client = new MeterClient(
      password         = password,
      subscriptions    = subscriptions,
      connectStartedAt = System.nanoTime(),
    )
    try
      Http.webSocketClient.connect(url, client).await: Unit
      client.awaitReady() match
        case Left(problem) =>
          client.finish()
          Left(problem)
        case Right(()) => Right(client)
    catch
      case NonFatal(error) =>
        client.finish()
        Left(client.describe(error = error))
