package com.worxbend.obsctl.agent

import com.worxbend.obsctl.agent.adapter.ClientQueue
import com.worxbend.obsctl.agent.domain.{GatewayDialer, GatewayFrameSink, GatewayLink, GatewayUnreachable}
import com.worxbend.obsctl.protocol.tunnel.TunnelProtocol
import java.util.concurrent.CompletableFuture
import scala.util.control.NonFatal
import wvlet.uni.http.{Http, Request, WebSocketContext, WebSocketHandler}

/** Dials a relay listener on loopback over plain ws://, setting the headers the edge would set after checking the
  * agent's certificate (SPEC 4.4). It stands in for the TLS dialer of T3.6.
  */
final class LoopbackGatewayDialer(port: Int, certificate: String) extends GatewayDialer:
  def dial(
    route:   String,
    headers: Map[String, String],
    sink:    GatewayFrameSink,
  ): Either[GatewayUnreachable, GatewayLink] =
    val edgeRequest = Request
      .get(s"ws://127.0.0.1:$port$route")
      .setHeader(TunnelProtocol.Headers.ClientCert, certificate)
      .setHeader(TunnelProtocol.Headers.ClientAddr, "127.0.0.1")
    val request = headers.foldLeft(edgeRequest) { case (built, (name, value)) => built.setHeader(name, value) }
    val handler = SinkHandler(sink = sink)
    try Right(handler.link(socket = Http.webSocketClient.connect(request, handler).await))
    catch case NonFatal(error) => Left(GatewayUnreachable(detail = error.toString))

/** Uni hands `connect`'s caller and the callbacks different context objects for one socket, so the handler keeps the
  * first link it makes and names that one everywhere.
  */
final private class SinkHandler(sink: GatewayFrameSink) extends WebSocketHandler:
  private val kept = CompletableFuture[GatewayLink]()

  /** The first call decides; later calls return the same link. */
  def link(socket: WebSocketContext): GatewayLink =
    kept.complete(ContextLink(socket = socket)): Unit
    kept.join()

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    sink.received(link = link(socket = ctx), frame = message)

  override def onBinaryMessage(ctx: WebSocketContext, message: Array[Byte]): Unit =
    sink.receivedBinary(link = link(socket = ctx))

  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
    sink.closed(link = link(socket = ctx), code = statusCode, reason = reason)

final private class ContextLink(socket: WebSocketContext) extends GatewayLink:
  def send(frame: String): Unit = socket.send(frame)

  def queuedBytes: Long = ClientQueue.queuedBytes(socket = socket)

  def close(code: Int, reason: String): Unit = socket.close(code, reason)
