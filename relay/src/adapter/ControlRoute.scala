package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.protocol.tunnel.{RelayMessage, TunnelProtocol}
import com.worxbend.obsctl.relay.application.{AdmitAgent, AgentControl, SessionLog}
import com.worxbend.obsctl.relay.domain.ControlChannel
import wvlet.uni.http.{
  HttpStatus,
  Request,
  RequestAttribute,
  Response,
  RxHttpFilter,
  WebSocketContext,
  WebSocketHandler,
}
import wvlet.uni.log.LogSupport
import wvlet.uni.rx.Rx

/** `/agent/v1/control` on the TLS-side listener: only the agent's certificate opens it, and its socket feeds
  * `AgentControl`.
  */
final class ControlRoute(admit: AdmitAgent, control: AgentControl, sessionLog: SessionLog) extends LogSupport:
  /** Runs before the upgrade, so a refused caller never gets a WebSocket (SPEC 4.2 rule 2). */
  val filter: RxHttpFilter = RxHttpFilter { (request, next) =>
    admit(certificateHeader = request.headerValues(TunnelProtocol.Headers.ClientCert)) match
      case Right(fingerprint) => next.handle(request.withAttribute(ControlRoute.AgentCertificate, fingerprint))
      case Left(refusal)      =>
        val caller = CallerAddress.of(request = request)
        warn(s"refused the control route to $caller: ${refusal.message}")
        sessionLog.refused(session = SessionLog.NoSession, reason = refusal.productPrefix, caller = caller)
        Rx.single(Response(HttpStatus.Forbidden_403))
  }

  val handler: Request => WebSocketHandler = _ => ControlSocket(control = control)

object ControlRoute:
  /** The fingerprint the filter admitted, so a reload can close this channel when that certificate is removed. */
  private[adapter] val AgentCertificate: RequestAttribute[CertificateFingerprint] =
    RequestAttribute("obsctl.agent-fingerprint")

final private class ControlSocket(control: AgentControl) extends WebSocketHandler:
  override def onOpen(ctx: WebSocketContext): Unit =
    control.opened(
      channel     = SocketControlChannel(socket = ctx),
      fingerprint = ctx.request.attribute(ControlRoute.AgentCertificate),
    )

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    control.received(channel = SocketControlChannel(socket = ctx), text = message)

  override def onBinaryMessage(ctx: WebSocketContext, message: Array[Byte]): Unit =
    control.receivedBinary(channel = SocketControlChannel(socket = ctx))

  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
    control.closed(channel = SocketControlChannel(socket = ctx))

/** Equal for the same socket, so each callback can wrap the context it is given. */
final private class SocketControlChannel(private val socket: WebSocketContext) extends ControlChannel:
  def send(message: RelayMessage): Unit = socket.send(message.toJson)

  def close(code: Int, reason: String): Unit = SocketClose.inBackground(socket = socket, code = code, reason = reason)

  override def equals(other: Any): Boolean = other match
    case that: SocketControlChannel => that.socket eq socket
    case _                          => false

  override def hashCode: Int = System.identityHashCode(socket)
