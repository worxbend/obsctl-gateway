package com.worxbend.obsctl.spikes.t07

import java.net.Socket
import java.security.cert.{CertificateException, X509Certificate}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import javax.net.ssl.{SSLEngine, X509ExtendedTrustManager}

/** Accepts a server whose leaf certificate fingerprint is in the current pin
  * set, read at every handshake. It extends X509ExtendedTrustManager so that
  * JSSE does not add its own host name check: the relay is dialled by IP
  * address and trusted by pin alone. Copied unchanged from spike T0.3.
  */
final class PinningTrustManager(initialPins: Set[Fingerprint])
    extends X509ExtendedTrustManager:
  private val pins = AtomicReference(initialPins)
  private val serverChecks = AtomicInteger(0)

  def addPin(pin: Fingerprint): Unit =
    val _ = pins.updateAndGet(_ + pin)

  def removePin(pin: Fingerprint): Unit =
    val _ = pins.updateAndGet(_ - pin)

  def serverCheckCount: Int = serverChecks.get()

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
    val _ = serverChecks.incrementAndGet()
    val leaf = chain.headOption.getOrElse(
      throw CertificateException("the server sent no certificate")
    )
    val fingerprint = Fingerprint.of(leaf)
    if !pins.get().contains(fingerprint) then
      throw CertificateException(
        s"server certificate ${fingerprint.canonical} is not pinned"
      )

  // This context only dials out; it never judges a client.
  private def refuseClient(): Nothing =
    throw CertificateException("this trust manager does not accept clients")
