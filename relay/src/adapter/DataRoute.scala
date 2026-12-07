package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.protocol.tunnel.{SessionId, TunnelProtocol}
import com.worxbend.obsctl.relay.application.{AdmitData, AgentSessions, SessionLog}
import com.worxbend.obsctl.relay.domain.{DataChannel, DataRefusal}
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

/** `/agent/v1/data` on the TLS-side listener: the agent's certificate and a session waiting for its channel open it,
  * and its socket carries that session's OBS frames unchanged (SPEC 4.3).
  */
final class DataRoute(admit: AdmitData, sessions: AgentSessions, sessionLog: SessionLog) extends LogSupport:
  /** Runs before the upgrade, so a refused caller never gets a WebSocket (SPEC 4.2 rule 2). */
  val filter: RxHttpFilter = RxHttpFilter { (request, next) =>
    admit(
      certificateHeader = request.headerValues(TunnelProtocol.Headers.ClientCert),
      sessionHeader     = request.headerValues(TunnelProtocol.Headers.Session),
    ) match
      case Right(sessionId) => next.handle(request.withAttribute(DataRoute.Claimed, sessionId))
      case Left(refusal)    =>
        val caller = CallerAddress.of(request = request)
        warn(s"refused the data route to $caller: ${refusal.message}")
        sessionLog.refused(
          session = DataRoute.sessionOf(refusal = refusal),
          reason  = DataRoute.reasonOf(refusal = refusal),
          caller  = caller,
        )
        Rx.single(Response(DataRoute.statusOf(refusal = refusal)))
  }

  val handler: Request => WebSocketHandler = _ => DataSocket(sessions = sessions)

object DataRoute:
  /** The session the filter claimed for this upgrade. */
  private[adapter] val Claimed: RequestAttribute[SessionId] = RequestAttribute("obsctl.claimed-session")

  private def sessionOf(refusal: DataRefusal): String = refusal match
    case DataRefusal.NoWaitingSession(sessionId)                    => sessionId.text
    case DataRefusal.NotTheAgent(_) | DataRefusal.UnreadableSession => SessionLog.NoSession

  private def reasonOf(refusal: DataRefusal): String = refusal match
    case DataRefusal.NotTheAgent(inner)  => inner.productPrefix
    case DataRefusal.UnreadableSession   => "UnreadableSession"
    case DataRefusal.NoWaitingSession(_) => "NoWaitingSession"

  private def statusOf(refusal: DataRefusal): HttpStatus = refusal match
    case DataRefusal.NotTheAgent(_)      => HttpStatus.Forbidden_403
    case DataRefusal.UnreadableSession   => HttpStatus.BadRequest_400
    case DataRefusal.NoWaitingSession(_) => HttpStatus.NotFound_404

/** One data channel; Uni makes one per upgrade. */
final private class DataSocket(sessions: AgentSessions) extends WebSocketHandler:
  override def onOpen(ctx: WebSocketContext): Unit =
    sessions.attach(sessionId = DataSocket.sessionOf(ctx = ctx), channel = SocketDataChannel(socket = ctx))

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    sessions.fromAgent(sessionId = DataSocket.sessionOf(ctx = ctx), frame = message)

  // The data channel carries text only (SPEC 4.3). 1003 is this relay's own close, so the client must not hear it.
  override def onBinaryMessage(ctx: WebSocketContext, message: Array[Byte]): Unit =
    val sessionId = DataSocket.sessionOf(ctx = ctx)
    sessions.closingLocally(sessionId = sessionId)
    SocketClose.inBackground(socket   = ctx, code = DataSocket.UnsupportedData, reason = DataSocket.TextOnly)

  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
    sessions.dataClosed(sessionId = DataSocket.sessionOf(ctx = ctx), code = statusCode, reason = reason)

private object DataSocket:
  private val UnsupportedData = 1003
  private val TextOnly        = "the data channel carries text only"

  private def sessionOf(ctx: WebSocketContext): SessionId =
    ctx.request
      .attribute(DataRoute.Claimed)
      .getOrElse(throw IllegalStateException("a data socket opened without passing the data route's filter"))

final private class SocketDataChannel(socket: WebSocketContext) extends DataChannel:
  def send(frame: String): Unit = socket.send(frame)

  def close(code: Int, reason: String): Unit = SocketClose.inBackground(socket = socket, code = code, reason = reason)
