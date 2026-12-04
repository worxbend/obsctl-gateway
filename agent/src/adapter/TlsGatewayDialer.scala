package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.domain.{
  AgentConfig,
  CertificateKind,
  ExpiryWarning,
  GatewayDialer,
  GatewayFrameSink,
  GatewayLink,
  GatewayUnreachable,
}
import com.worxbend.obsctl.kernel.{CertificateFingerprint, IdentityError, Pkcs12Identity}
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference
import scala.util.control.NonFatal
import wvlet.uni.http.{Http, Request, WebSocketContext, WebSocketHandler}
import wvlet.uni.log.LogSupport

/** Dials the relay's TLS door: one pinning context, the agent's identity, and only a certificate in the pin set. */
final class TlsGatewayDialer private (
  host:        String,
  port:        Int,
  identity:    Pkcs12Identity,
  certificate: Option[X509Certificate],
) extends GatewayDialer with LogSupport:

  /** Installs the pinning context before the first connection (F17). A later call only swaps the pin supplier. */
  def attach(pins: () => Set[CertificateFingerprint]): Unit =
    GatewayTls.install(identity = identity, pins = pins)
    noteIdentity()

  def dial(
    route:   String,
    headers: Map[String, String],
    sink:    GatewayFrameSink,
  ): Either[GatewayUnreachable, GatewayLink] =
    val startedAt = Instant.now()
    val handler   = TlsHandler(sink = sink, startedAt = startedAt, peerFingerprint = peerFingerprint)
    try
      val socket =
        Http.webSocketClient.connect(request = upgrade(route = route, headers = headers), handler = handler).await
      Right(handler.link(socket = socket))
    catch case NonFatal(error) => Left(GatewayUnreachable(detail = refusal(error)))

  private def upgrade(route: String, headers: Map[String, String]): Request =
    headers.foldLeft(Request.get(s"wss://$host:$port$route")) { case (built, (name, header)) =>
      built.setHeader(name, header)
    }

  private def peerFingerprint(startedAt: Instant): Option[CertificateFingerprint] =
    GatewaySession.newestPeer(port = port, notBefore = startedAt).map { seen =>
      noteRelay(seen)
      CertificateFingerprint.of(seen)
    }

  private def noteIdentity(): Unit =
    certificate match
      case None                      => warn("the identity certificate expiry could not be read")
      case Some(identityCertificate) =>
        noteExpiry(kind = CertificateKind.Identity, certificate = identityCertificate)

  private def noteRelay(seen: X509Certificate): Unit =
    noteExpiry(kind = CertificateKind.Relay, certificate = seen)

  private def noteExpiry(kind: CertificateKind, certificate: X509Certificate): Unit =
    val fingerprint = CertificateFingerprint.of(certificate)
    ExpiryLog.once(
      kind        = kind,
      fingerprint = fingerprint,
      expiresAt   = certificate.getNotAfter.toInstant,
      now         = Instant.now(),
      log         = message => warn(message),
    )

  private def refusal(error: Throwable): String =
    val detail = Option(error.getMessage).filterNot(_.isBlank).getOrElse(error.getClass.getSimpleName)
    s"the relay TLS door did not open: $detail"

object TlsGatewayDialer:
  def open(config: AgentConfig): Either[IdentityError, TlsGatewayDialer] =
    Pkcs12Identity.load(file = config.identity.file, password = config.identity.password).map { loaded =>
      new TlsGatewayDialer(
        host        = config.gateway.host,
        port        = config.gateway.port,
        identity    = loaded,
        certificate = IdentityCertificate.read(file = config.identity.file, password = config.identity.password),
      )
    }

/** Logs each expiry warning once per fingerprint for this process (R11). */
private object ExpiryLog:
  private val warned = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()

  def once(
    kind:        CertificateKind,
    fingerprint: CertificateFingerprint,
    expiresAt:   Instant,
    now:         Instant,
    log:         String => Unit,
  ): Unit =
    ExpiryWarning.warning(kind = kind, fingerprint = fingerprint, expiresAt = expiresAt, now = now).foreach { message =>
      if warned.add(s"$kind:${fingerprint.canonical}") then log(message)
    }

final private class TlsHandler(
  sink:            GatewayFrameSink,
  startedAt:       Instant,
  peerFingerprint: Instant => Option[CertificateFingerprint],
) extends WebSocketHandler:
  private val kept = CompletableFuture[GatewayLink]()

  def link(socket: WebSocketContext): GatewayLink =
    kept.complete(TlsLink(socket = socket, startedAt = startedAt, peerFingerprint = peerFingerprint)): Unit
    kept.join()

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    sink.received(link = link(socket = ctx), frame = message)

  override def onBinaryMessage(ctx: WebSocketContext, message: Array[Byte]): Unit =
    sink.receivedBinary(link = link(socket = ctx))

  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
    sink.closed(link = link(socket = ctx), code = statusCode, reason = reason)

final private class TlsLink(
  socket:          WebSocketContext,
  startedAt:       Instant,
  peerFingerprint: Instant => Option[CertificateFingerprint],
) extends GatewayLink:
  private val cached = AtomicReference[Option[CertificateFingerprint]](None)

  override def relayFingerprint: Option[CertificateFingerprint] = cached.get().orElse(remember())

  def send(frame: String): Unit = socket.send(frame)

  def queuedBytes: Long = ClientQueue.queuedBytes(socket = socket)

  def close(code: Int, reason: String): Unit = socket.close(code, reason)

  private def remember(): Option[CertificateFingerprint] =
    val found = peerFingerprint(startedAt)
    found.foreach(fingerprint => cached.set(Some(fingerprint)))
    found
