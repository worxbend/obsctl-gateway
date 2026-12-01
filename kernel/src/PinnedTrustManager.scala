package com.worxbend.obsctl.kernel

import java.net.Socket
import java.security.cert.{CertificateException, X509Certificate}
import javax.net.ssl.{SSLEngine, X509ExtendedTrustManager}

/** Trusts only leaf certificates the supplier currently pins.
  *
  * Extends `X509ExtendedTrustManager` so JSSE adds no host-name check: the relay is dialled by IP and trusted by pin
  * alone.
  */
final class PinnedTrustManager(pins: () => Set[CertificateFingerprint]) extends X509ExtendedTrustManager:
  override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit =
    requirePinned(chain)

  override def checkServerTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit =
    requirePinned(chain)

  override def checkServerTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit =
    requirePinned(chain)

  override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit =
    refuseClients()

  override def checkClientTrusted(chain: Array[X509Certificate], authType: String, socket: Socket): Unit =
    refuseClients()

  override def checkClientTrusted(chain: Array[X509Certificate], authType: String, engine: SSLEngine): Unit =
    refuseClients()

  /** Called outside a handshake. Pins are not CAs, so this does not read the supplier. */
  override def getAcceptedIssuers: Array[X509Certificate] = Array.empty

  private def requirePinned(chain: Array[X509Certificate]): Unit =
    val fingerprint = CertificateFingerprint.of(leaf(chain))
    if !pins().contains(fingerprint) then
      throw CertificateException(s"server certificate ${fingerprint.canonical} is not pinned")

  /** JSSE presents the peer first. The pin is that certificate, not an issuer behind it. */
  private def leaf(chain: Array[X509Certificate]): X509Certificate =
    Option(chain).flatMap(_.headOption).getOrElse(throw CertificateException("the server presented no certificate"))

  private def refuseClients(): Nothing =
    throw CertificateException("this trust manager does not accept clients")
