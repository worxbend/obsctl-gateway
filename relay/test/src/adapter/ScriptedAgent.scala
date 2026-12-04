package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, RelayMessage, SessionId, TunnelProtocol}
import java.util.concurrent.{CompletableFuture, LinkedBlockingQueue, TimeUnit}
import wvlet.uni.http.{Http, Request, WebSocketContext, WebSocketHandler}

final case class Closed(code: Int, reason: String)

/** A control channel to the relay's TLS-side listener, carrying the certificate header the edge would set, that can
  * open data channels for the sessions the relay asks for.
  */
final class ScriptedAgent private (
  port:        Int,
  certificate: String,
  socket:      WebSocketContext,
  recorder:    ScriptedAgent.Recorder,
):
  def send(message: AgentMessage): Unit = socket.send(message.toJson)

  def nextMessage(): RelayMessage =
    RelayMessage.fromJson(text = recorder.nextText()).fold(error => throw AssertionError(error.message), identity)

  /** The next control message, or none when `timeoutMillis` passes with the queue empty. */
  def pollMessage(timeoutMillis: Long): Option[RelayMessage] =
    recorder.pollText(timeoutMillis = timeoutMillis).map { text =>
      RelayMessage.fromJson(text = text).fold(error => throw AssertionError(error.message), identity)
    }

  /** The next `OpenSession`; any other message first fails the test. */
  def nextOpenSession(): RelayMessage.OpenSession = nextMessage() match
    case open: RelayMessage.OpenSession => open
    case other                          => throw AssertionError(s"expected OpenSession, got $other")

  /** Opens the data channel of `sessionId`, as the agent does before it sends `SessionReady`. */
  def openData(sessionId: SessionId): ScriptedData =
    val recorder = ScriptedAgent.Recorder()
    val request  = Request
      .get(s"ws://127.0.0.1:$port${TunnelProtocol.Routes.Data}")
      .setHeader(TunnelProtocol.Headers.ClientCert, certificate)
      .setHeader(TunnelProtocol.Headers.Session, sessionId.text)
    ScriptedData(socket = Http.webSocketClient.connect(request, recorder).await, recorder = recorder)

  def awaitClose(): Closed = recorder.awaitClose()

  def awaitClose(timeoutMillis: Long): Closed = recorder.awaitClose(timeoutMillis = timeoutMillis)

  def close(): Unit = socket.close()

object ScriptedAgent:
  private val TimeoutMillis = 5000L

  def connect(port: Int, certificate: String): ScriptedAgent =
    val recorder = Recorder()
    val request  = Request
      .get(s"ws://127.0.0.1:$port${TunnelProtocol.Routes.Control}")
      .setHeader(TunnelProtocol.Headers.ClientCert, certificate)
    ScriptedAgent(
      port        = port,
      certificate = certificate,
      socket      = Http.webSocketClient.connect(request, recorder).await,
      recorder    = recorder,
    )

  final private[adapter] class Recorder extends WebSocketHandler:
    private val texts  = LinkedBlockingQueue[String]()
    private val closed = CompletableFuture[Closed]()

    override def onTextMessage(ctx: WebSocketContext, message: String): Unit = texts.put(message)

    override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
      val _ = closed.complete(Closed(code = statusCode, reason = reason))

    def nextText(): String =
      Option(texts.poll(TimeoutMillis, TimeUnit.MILLISECONDS)).getOrElse(throw AssertionError("no text frame came"))

    def pollText(timeoutMillis: Long): Option[String] =
      Option(texts.poll(timeoutMillis, TimeUnit.MILLISECONDS))

    def awaitClose(): Closed = awaitClose(timeoutMillis = TimeoutMillis)

    def awaitClose(timeoutMillis: Long): Closed = closed.get(timeoutMillis, TimeUnit.MILLISECONDS)

/** The agent's end of one data channel: raw OBS frames of one session. */
final class ScriptedData private[adapter] (socket: WebSocketContext, recorder: ScriptedAgent.Recorder):
  def send(frame: String): Unit = socket.send(frame)

  def nextText(): String = recorder.nextText()

  def awaitClose(): Closed = recorder.awaitClose()

  def awaitClose(timeoutMillis: Long): Closed = recorder.awaitClose(timeoutMillis = timeoutMillis)

  def sendBinary(bytes: Array[Byte]): Unit = socket.send(bytes)

  def close(code: Int, reason: String): Unit = socket.close(code, reason)
