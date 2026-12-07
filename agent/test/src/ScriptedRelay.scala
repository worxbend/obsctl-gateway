package com.worxbend.obsctl.agent

import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, RelayMessage, TunnelProtocol}
import java.util.concurrent.{CompletableFuture, LinkedBlockingQueue, TimeUnit}
import wvlet.uni.http.{Http, HttpServer, WebSocketContext, WebSocketHandler}

final case class Closed(code: Int, reason: String)

/** The relay's control and data routes: it records what the agent sends, and sends only what a test tells it to. One
  * agent at a time, with any number of data channels.
  */
final class ScriptedRelay private (
  server:       HttpServer,
  recorder:     ScriptedRelay.Recorder,
  dataChannels: LinkedBlockingQueue[ScriptedDataChannel],
) extends AutoCloseable:
  def port: Int = server.localPort

  /** The next data channel the agent asked for, in the order of their upgrade requests. */
  def nextDataChannel(): ScriptedDataChannel =
    Option(dataChannels.poll(ScriptedRelay.TimeoutMillis, TimeUnit.MILLISECONDS))
      .getOrElse(throw AssertionError("the agent opened no data channel"))

  /** No data channel is waiting to be taken by `nextDataChannel`. */
  def hasNoNewDataChannel: Boolean = dataChannels.isEmpty

  def nextText(): String =
    Option(recorder.texts.poll(ScriptedRelay.TimeoutMillis, TimeUnit.MILLISECONDS))
      .getOrElse(throw AssertionError("no control message from the agent"))

  def nextMessage(): AgentMessage =
    AgentMessage.fromJson(text = nextText()).fold(error => throw AssertionError(error.message), identity)

  def send(message: RelayMessage): Unit = sendText(text = message.toJson)

  def sendText(text: String): Unit = socket.send(text)

  def sendBinary(bytes: Array[Byte]): Unit = socket.send(bytes)

  /** The certificate header the agent's upgrade carried. */
  def certificateHeader: Option[String] = socket.request.header(TunnelProtocol.Headers.ClientCert)

  def awaitClose(): Closed = recorder.closed.get(ScriptedRelay.TimeoutMillis, TimeUnit.MILLISECONDS)

  override def close(): Unit = server.stop()

  private def socket: WebSocketContext =
    recorder.opened.get(ScriptedRelay.TimeoutMillis, TimeUnit.MILLISECONDS)

object ScriptedRelay:
  private[agent] val TimeoutMillis = 5000L

  def start(): ScriptedRelay = listen(port = 0)

  /** `port` 0 asks the system to choose. A restart binds the port the previous relay released. */
  def listen(port: Int): ScriptedRelay =
    val recorder     = Recorder()
    val dataChannels = LinkedBlockingQueue[ScriptedDataChannel]()
    val server       = Http.server
      .withName("scripted-relay")
      .withHost("127.0.0.1")
      .withPort(port)
      .withShutdownTimeoutMillis(0)
      .withWebSocketRoute(TunnelProtocol.Routes.Control)(_ => recorder)
      .withWebSocketRoute(TunnelProtocol.Routes.Data) { upgrade =>
        val channel = ScriptedDataChannel(upgrade = upgrade)
        dataChannels.put(channel)
        channel
      }
      .start()
    ScriptedRelay(server = server, recorder = recorder, dataChannels = dataChannels)

  final private class Recorder extends WebSocketHandler:
    val opened: CompletableFuture[WebSocketContext] = CompletableFuture()
    val texts: LinkedBlockingQueue[String]          = LinkedBlockingQueue()
    val closed: CompletableFuture[Closed]           = CompletableFuture()

    override def onOpen(ctx: WebSocketContext): Unit =
      val _ = opened.complete(ctx)

    override def onTextMessage(ctx: WebSocketContext, message: String): Unit = texts.put(message)

    override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
      val _ = closed.complete(Closed(code = statusCode, reason = reason))
