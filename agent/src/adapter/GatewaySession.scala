package com.worxbend.obsctl.agent.adapter

import java.security.cert.X509Certificate
import java.time.Instant
import javax.net.ssl.{SSLContext, SSLPeerUnverifiedException, SSLSession, SSLSessionContext}
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.EnumerationHasAsScala

/** The relay certificate on the newest client session for this port.
  *
  * The JDK WebSocket does not expose its session. Sessions land in the default context, which is the one context
  * installed at start (F17). The kernel drops cached sessions when a handshake starts, so the session created at or
  * after `notBefore` is the one that finished this handshake. It can show up a moment after `connect` returns.
  */
private[adapter] object GatewaySession:
  private val Attempts    = 10
  private val PauseMillis = 20L
  private val UnknownPort = -1

  def newestPeer(port: Int, notBefore: Instant): Option[X509Certificate] =
    seek(port = port, notBeforeMillis = notBefore.toEpochMilli, left = Attempts)

  @tailrec
  private def seek(port: Int, notBeforeMillis: Long, left: Int): Option[X509Certificate] =
    lookup(port = port, notBeforeMillis = notBeforeMillis) match
      case found @ Some(_)   => found
      case None if left <= 1 => None
      case None              =>
        Thread.sleep(PauseMillis)
        seek(port = port, notBeforeMillis = notBeforeMillis, left = left - 1)

  private def lookup(port: Int, notBeforeMillis: Long): Option[X509Certificate] =
    sessions
      .filter(session => matches(session = session, port = port, notBeforeMillis = notBeforeMillis))
      .flatMap(session =>
        peer(session).map(certificate => Seen(createdAt = session.getCreationTime, certificate = certificate))
      )
      .maxByOption(_.createdAt)
      .map(_.certificate)

  private def sessions: List[SSLSession] =
    Option(SSLContext.getDefault.getClientSessionContext).toList.flatMap(sessionsOf)

  private def sessionsOf(context: SSLSessionContext): List[SSLSession] =
    Option(context.getIds).toList.flatMap(_.asScala).flatMap(id => Option(context.getSession(id)))

  private def matches(session: SSLSession, port: Int, notBeforeMillis: Long): Boolean =
    val peerPort = session.getPeerPort
    (peerPort == port || peerPort == UnknownPort) && session.getCreationTime >= notBeforeMillis

  private def peer(session: SSLSession): Option[X509Certificate] =
    try Option(session.getPeerCertificates).flatMap(_.collectFirst { case certificate: X509Certificate => certificate })
    catch case _: SSLPeerUnverifiedException => None

  final private case class Seen(createdAt: Long, certificate: X509Certificate)
