package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.protocol.tunnel.TunnelProtocol
import com.worxbend.obsctl.relay.application.{AdmitTlsClient, SessionLog}
import com.worxbend.obsctl.relay.domain.TlsClientRefusal
import wvlet.uni.http.{HttpStatus, Request, Response, RxHttpFilter, WebSocketHandler}
import wvlet.uni.log.LogSupport
import wvlet.uni.rx.Rx

/** `/` on the TLS-side listener: a fingerprint listed under `clients`, then the same handshake as the plain door
  * (SPEC 4.2 rules 1–2). A missing fingerprint header is a refusal, never a pass.
  */
final class TlsClientRoute(admit: AdmitTlsClient, clientRoute: ClientRoute, sessionLog: SessionLog)
    extends LogSupport:
  /** Runs before the upgrade, so a refused caller never sees a WebSocket (SPEC 4.2 rule 2). */
  val filter: RxHttpFilter = RxHttpFilter { (request, next) =>
    admit(certificateHeader = request.headerValues(TunnelProtocol.Headers.ClientCert)) match
      case Right(fingerprint) =>
        clientRoute.filter.apply(
          request = request.withAttribute(ClientRoute.TlsCertificate, fingerprint),
          next    = next,
        )
      case Left(refusal) =>
        val caller = CallerAddress.of(request = request)
        warn(s"refused a TLS client upgrade from $caller: ${refusal.message}")
        sessionLog.refused(session = SessionLog.NoSession, reason = refusal.productPrefix, caller = caller)
        Rx.single(Response(TlsClientRoute.statusOf(refusal = refusal)))
  }

  val handler: Request => WebSocketHandler = clientRoute.handler

object TlsClientRoute:
  private def statusOf(refusal: TlsClientRefusal): HttpStatus = refusal match
    case TlsClientRefusal.UnreadableCertificate(_) => HttpStatus.Forbidden_403
    case TlsClientRefusal.NotAClient(_)            => HttpStatus.Forbidden_403
