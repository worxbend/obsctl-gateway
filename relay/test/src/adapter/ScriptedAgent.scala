package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, RelayMessage, TunnelProtocol}
import java.util.concurrent.{CompletableFuture, LinkedBlockingQueue, TimeUnit}
import wvlet.uni.http.{Http, Request, WebSocketContext, WebSocketHandler}

final case class Closed(code: Int, reason: String)

/** A control channel to the relay's TLS-side listener, carrying the certificate header the edge would set. */
final class ScriptedAgent private (socket: WebSocketContext, recorder: ScriptedAgent.Recorder):
  def send(message: AgentMessage): Unit = socket.send(message.toJson)

  def nextMessage(): RelayMessage =
    val text = Option(recorder.texts.poll(ScriptedAgent.TimeoutMillis, TimeUnit.MILLISECONDS))
      .getOrElse(throw AssertionError("no control message from the relay"))
    RelayMessage.fromJson(text = text).fold(error => throw AssertionError(error.message), identity)

  def awaitClose(): Closed = recorder.closed.get(ScriptedAgent.TimeoutMillis, TimeUnit.MILLISECONDS)

  def close(): Unit = socket.close()

object ScriptedAgent:
  private val TimeoutMillis = 5000L

  def connect(port: Int, certificate: String): ScriptedAgent =
    val recorder = Recorder()
    val request  = Request
      .get(s"ws://127.0.0.1:$port${TunnelProtocol.Routes.Control}")
      .setHeader(TunnelProtocol.Headers.ClientCert, certificate)
    ScriptedAgent(socket = Http.webSocketClient.connect(request, recorder).await, recorder = recorder)

  final private class Recorder extends WebSocketHandler:
    val texts: LinkedBlockingQueue[String] = LinkedBlockingQueue()
    val closed: CompletableFuture[Closed]  = CompletableFuture()

    override def onTextMessage(ctx: WebSocketContext, message: String): Unit = texts.put(message)

    override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
      val _ = closed.complete(Closed(code = statusCode, reason = reason))
