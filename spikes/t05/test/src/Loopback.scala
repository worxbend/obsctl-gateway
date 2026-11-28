package com.worxbend.obsctl.spikes.t05

import wvlet.uni.http.*

import java.util.concurrent.{CompletableFuture, LinkedBlockingQueue, TimeUnit}

final case class Closed(code: Int, reason: String)

/** Records the callbacks of one WebSocket connection so a test can wait on
  * them.
  */
final class RecordingHandler extends WebSocketHandler:
  private val texts = LinkedBlockingQueue[String]()
  private val opened = CompletableFuture[WebSocketContext]()
  private val closed = CompletableFuture[Closed]()

  override def onOpen(ctx: WebSocketContext): Unit =
    val _ = opened.complete(ctx)

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    texts.put(message)

  override def onClose(
      ctx: WebSocketContext,
      statusCode: Int,
      reason: String
  ): Unit =
    val _ = closed.complete(Closed(code = statusCode, reason = reason))

  def awaitOpen(): WebSocketContext =
    opened.get(Loopback.TimeoutMillis, TimeUnit.MILLISECONDS)

  def awaitClose(timeoutMillis: Long): Closed =
    closed.get(timeoutMillis, TimeUnit.MILLISECONDS)

  def isClosed: Boolean = closed.isDone

  def nextText(): String =
    Option(texts.poll(Loopback.TimeoutMillis, TimeUnit.MILLISECONDS))
      .getOrElse(throw AssertionError("no text message within the timeout"))

/** Sends every text message back and records how the connection closed. */
final class EchoingHandler extends WebSocketHandler:
  private val recorder = RecordingHandler()

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    ctx.send(message)

  override def onClose(
      ctx: WebSocketContext,
      statusCode: Int,
      reason: String
  ): Unit =
    recorder.onClose(ctx = ctx, statusCode = statusCode, reason = reason)

  def awaitClose(timeoutMillis: Long): Closed =
    recorder.awaitClose(timeoutMillis)

/** Servers on a free loopback port and Uni clients that dial them. */
object Loopback:
  val TimeoutMillis = 5000L

  def server: HttpServerConfig =
    Http.server.withPort(0).withShutdownTimeoutMillis(0)

  /** A server whose route at `path` uses `handler` for its one connection. */
  def serving(path: String, handler: WebSocketHandler): HttpServerConfig =
    server.withWebSocketRoute(path)(_ => handler)

  def url(server: HttpServer, path: String): String =
    s"ws://127.0.0.1:${server.localPort}${path}"

  def connect(
      server: HttpServer,
      path: String,
      handler: WebSocketHandler
  ): WebSocketContext =
    Http.webSocketClient
      .connect(url(server = server, path = path), handler)
      .await

  def connect(request: Request, handler: WebSocketHandler): WebSocketContext =
    Http.webSocketClient.connect(request, handler).await

  def millisSince(startedNanos: Long): Long =
    (System.nanoTime() - startedNanos) / 1_000_000L

  /** Tests that assert timing or run long run only with OBSCTL_SLOW=1 (SPEC
    * 10).
    */
  def isSlowEnabled: Boolean = sys.env.get("OBSCTL_SLOW").contains("1")
