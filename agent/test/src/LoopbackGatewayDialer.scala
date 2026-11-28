package com.worxbend.obsctl.agent

import com.worxbend.obsctl.agent.domain.{GatewayDialer, GatewayFrameSink, GatewayLink, GatewayUnreachable}
import com.worxbend.obsctl.protocol.tunnel.TunnelProtocol
import scala.util.control.NonFatal
import wvlet.uni.http.{Http, Request, WebSocketContext, WebSocketHandler}

/** Dials a relay listener on loopback over plain ws://, setting the headers the edge would set after checking the
  * agent's certificate (SPEC 4.4). It stands in for the TLS dialer of T3.6.
  */
final class LoopbackGatewayDialer(port: Int, certificate: String) extends GatewayDialer:
  def dial(route: String, sink: GatewayFrameSink): Either[GatewayUnreachable, GatewayLink] =
    val request = Request
      .get(s"ws://127.0.0.1:$port$route")
      .setHeader(TunnelProtocol.Headers.ClientCert, certificate)
      .setHeader(TunnelProtocol.Headers.ClientAddr, "127.0.0.1")
    try Right(ContextLink(socket = Http.webSocketClient.connect(request, SinkHandler(sink = sink)).await))
    catch case NonFatal(error) => Left(GatewayUnreachable(detail = error.toString))

final private class SinkHandler(sink: GatewayFrameSink) extends WebSocketHandler:
  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    sink.received(link = ContextLink(socket = ctx), frame = message)

  override def onBinaryMessage(ctx: WebSocketContext, message: Array[Byte]): Unit =
    sink.receivedBinary(link = ContextLink(socket = ctx))

  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
    sink.closed(code = statusCode, reason = reason)

final private class ContextLink(socket: WebSocketContext) extends GatewayLink:
  def send(frame: String): Unit = socket.send(frame)

  def close(code: Int, reason: String): Unit = socket.close(code, reason)
