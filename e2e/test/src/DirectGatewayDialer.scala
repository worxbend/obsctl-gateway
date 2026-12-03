package com.worxbend.obsctl.e2e

import com.worxbend.obsctl.agent.adapter.ClientQueue
import com.worxbend.obsctl.agent.domain.{GatewayDialer, GatewayFrameSink, GatewayLink, GatewayUnreachable}
import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.protocol.tunnel.TunnelProtocol
import java.util.concurrent.CompletableFuture
import scala.util.control.NonFatal
import wvlet.uni.http.{Http, Request, WebSocketContext, WebSocketHandler}

/** Dials the relay's TLS-side listener at `host` (URL form) over plain ws://, with the two headers the edge sets once
  * it has checked the agent's certificate (SPEC 4.4). It stands in for the edge and the TLS dialer of T3.6, so it lives
  * in test sources only.
  */
final class DirectGatewayDialer(host: String, tlsSidePort: Int, agentCertificate: CertificateFingerprint)
    extends GatewayDialer:
  def dial(
    route:   String,
    headers: Map[String, String],
    sink:    GatewayFrameSink,
  ): Either[GatewayUnreachable, GatewayLink] =
    val edgeRequest = Request
      .get(s"ws://$host:$tlsSidePort$route")
      .setHeader(TunnelProtocol.Headers.ClientCert, agentCertificate.canonical)
      .setHeader(TunnelProtocol.Headers.ClientAddr, "127.0.0.1")
    val request = headers.foldLeft(edgeRequest) { case (built, (name, value)) => built.setHeader(name, value) }
    val handler = OneLinkHandler(sink = sink)
    try Right(handler.link(socket = Http.webSocketClient.connect(request, handler).await))
    catch case NonFatal(error) => Left(GatewayUnreachable(detail = error.toString))

/** Uni hands `connect`'s caller and the callbacks different context objects for one socket, while `GatewayFrameSink`
  * needs one link per socket; the handler keeps the first link it makes and names that one everywhere.
  */
final private class OneLinkHandler(sink: GatewayFrameSink) extends WebSocketHandler:
  private val kept = CompletableFuture[GatewayLink]()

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
