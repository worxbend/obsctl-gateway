package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.relay.application.{
  AdmitClient,
  AdmittedClient,
  ClientHandshakes,
  ClientLockout,
  HandshakeSession,
  SessionLog,
}
import com.worxbend.obsctl.relay.domain.{
  AddressBlock,
  ClientConnection,
  ClientOrigin,
  ClientRefusal,
  RelayConfigSource,
  SessionPermit,
}
import java.util.concurrent.atomic.AtomicReference
import scala.util.control.NonFatal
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

/** `/` on the plain listener: refuses before the upgrade what cannot be served, then runs the OBS handshake with the
  * client. The relay never sends `Sec-WebSocket-Protocol` (F2, F18); Uni does not echo one.
  */
final class ClientRoute(
  admit:         AdmitClient,
  handshakes:    ClientHandshakes,
  configuration: RelayConfigSource,
  lockout:       ClientLockout,
  sessionLog:    SessionLog,
) extends LogSupport:
  /** Runs before the upgrade, so a refused client never sees a WebSocket close it would take for a wrong password (F5).
    * Address checks come before the session checks (SPEC 4.2 rule 2): a blocked address is not a 503.
    */
  val filter: RxHttpFilter = RxHttpFilter { (request, next) =>
    val caller = CallerAddress.of(request = request)
    addressRefusal(caller = caller) match
      case Some(refusal) => refuse(caller = caller, refusal = refusal)
      case None          =>
        admit(subprotocols = ClientRoute.subprotocols(request = request)) match
          case Right(admitted) => next.handle(request.withAttribute(ClientRoute.Admitted, admitted))
          case Left(refusal)   => refuse(caller = caller, refusal = refusal)
  }

  private def addressRefusal(caller: String): Option[ClientRefusal] =
    val allowed = configuration.current.allowedAddresses
    if !AddressBlock.allows(caller = caller, blocks = allowed) then Some(ClientRefusal.AddressNotAllowed)
    else if lockout.isLocked(caller = caller, nowNanos = System.nanoTime()) then Some(ClientRefusal.AddressLockedOut)
    else None

  private def refuse(caller: String, refusal: ClientRefusal): Rx[Response] =
    warn(s"refused a client upgrade from $caller: ${refusal.message}")
    sessionLog.refused(session = SessionLog.NoSession, reason = refusal.productPrefix, caller = caller)
    Rx.single(Response(ClientRoute.statusOf(refusal = refusal)))

  val handler: Request => WebSocketHandler = _ => ClientSocket(handshakes = handshakes)

object ClientRoute:
  private val SubprotocolHeader = "Sec-WebSocket-Protocol"

  /** What the filter admitted, so Hello uses those versions and the close frees that slot. */
  private[adapter] val Admitted: RequestAttribute[AdmittedClient] = RequestAttribute("obsctl.admitted")

  /** The fingerprint the TLS filter admitted. Absent on the plain door. */
  private[adapter] val TlsCertificate: RequestAttribute[CertificateFingerprint] =
    RequestAttribute("obsctl.tls-client")

  /** The header may repeat, and each value may list several names separated by commas. */
  private def subprotocols(request: Request): Seq[String] =
    request.headerValues(SubprotocolHeader).flatMap(_.split(',')).map(_.trim).filter(_.nonEmpty)

  private def statusOf(refusal: ClientRefusal): HttpStatus = refusal match
    case ClientRefusal.AddressNotAllowed => HttpStatus.Forbidden_403
    case ClientRefusal.AddressLockedOut  => HttpStatus.TooManyRequests_429
    case ClientRefusal.MsgPackRequested  => HttpStatus.BadRequest_400
    case ClientRefusal.AgentOffline | ClientRefusal.ObsUnreachable | ClientRefusal.SessionLimit |
        ClientRefusal.PendingHandshakes =>
      HttpStatus.ServiceUnavailable_503

/** One client socket; Uni makes one per upgrade. Every callback is passed on to its `HandshakeSession`. */
final private class ClientSocket(handshakes: ClientHandshakes) extends WebSocketHandler:
  private val session    = AtomicReference[Option[HandshakeSession]](None)
  private val connection = AtomicReference[Option[SocketClientConnection]](None)

  override def onOpen(ctx: WebSocketContext): Unit =
    val admitted = ctx.request
      .attribute(ClientRoute.Admitted)
      .getOrElse(throw IllegalStateException("a client socket opened without passing the client route's filter"))
    admitted.permit.adopt()
    val socket = SocketClientConnection(socket = ctx, permit = admitted.permit)
    connection.set(Some(socket))
    try
      val started = handshakes.begin(
        versions   = admitted.versions,
        connection = socket,
        caller     = CallerAddress.of(request = ctx.request),
        origin     = ctx.request
          .attribute(ClientRoute.TlsCertificate)
          .fold(ClientOrigin.Plain)(fingerprint => ClientOrigin.Tls(fingerprint = fingerprint)),
      )
      session.set(Some(started))
    catch
      case NonFatal(error) =>
        handshakes.forget(connection = socket)
        socket.release()
        throw error

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    session.get().foreach(_.received(frame = message))

  override def onBinaryMessage(ctx: WebSocketContext, message: Array[Byte]): Unit =
    session.get().foreach(_.receivedBinary())

  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
    connection.get() match
      case Some(socket) =>
        handshakes.forget(connection = socket)
        socket.release()
      case None =>
        ctx.request.attribute(ClientRoute.Admitted).foreach(_.permit.release())
    session.get().foreach(_.disconnected())

final private class SocketClientConnection(socket: WebSocketContext, permit: SessionPermit) extends ClientConnection:
  def send(frame: String): Unit = socket.send(frame)

  def close(code: Int, reason: String): Unit = SocketClose.inBackground(socket = socket, code = code, reason = reason)

  def identified(): Unit = permit.identified()

  /** Idempotent: `onClose` and a failed open may both reach the same slot. */
  def release(): Unit = permit.release()
