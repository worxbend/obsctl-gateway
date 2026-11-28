package com.worxbend.obsctl.spikes.t06

import java.net.Socket
import java.security.cert.{CertificateException, X509Certificate}
import javax.net.ssl.{SSLEngine, X509ExtendedTrustManager}

/** Accepts a server whose leaf certificate is one of a fixed set of pins (here
  * relay A and relay B), so that the probes can see which of the two the edge
  * presents.
  */
final class PinnedServerTrust(pins: Set[Fingerprint])
    extends X509ExtendedTrustManager:
  override def checkServerTrusted(
      chain: Array[X509Certificate],
      authType: String
  ): Unit = requirePinned(chain)
  override def checkServerTrusted(
      chain: Array[X509Certificate],
      authType: String,
      socket: Socket
  ): Unit =
    requirePinned(chain)
  override def checkServerTrusted(
      chain: Array[X509Certificate],
      authType: String,
      engine: SSLEngine
  ): Unit =
    requirePinned(chain)

  override def checkClientTrusted(
      chain: Array[X509Certificate],
      authType: String
  ): Unit = refuseClient()
  override def checkClientTrusted(
      chain: Array[X509Certificate],
      authType: String,
      socket: Socket
  ): Unit =
    refuseClient()
  override def checkClientTrusted(
      chain: Array[X509Certificate],
      authType: String,
      engine: SSLEngine
  ): Unit =
    refuseClient()

  override def getAcceptedIssuers: Array[X509Certificate] = Array.empty

  private def requirePinned(chain: Array[X509Certificate]): Unit =
    val leaf = chain.headOption.getOrElse(
      throw CertificateException("the server sent no certificate")
    )
    val fingerprint = Fingerprint.of(leaf)
    if !pins.contains(fingerprint) then
      throw CertificateException(
        s"server certificate $fingerprint is not pinned"
      )

  private def refuseClient(): Nothing = throw CertificateException(
    "this trust manager does not accept clients"
  )
