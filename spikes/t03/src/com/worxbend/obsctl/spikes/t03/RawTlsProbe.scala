package com.worxbend.obsctl.spikes.t03

import java.io.{BufferedReader, IOException, InputStreamReader}
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import javax.net.ssl.{
  KeyManager,
  SSLContext,
  SSLSocket,
  TrustManager,
  X509TrustManager
}
import scala.util.Using

/** Plain JSSE sockets with their own `SSLContext`, for checks the default
  * context cannot make.
  */
object RawTlsProbe:
  private val ReadTimeoutMillis = 5000

  /** A TLS connection with no client certificate that waits for the edge to
    * speak first: the alert that refused it, or a note that the edge kept it
    * open. TLS 1.3 completes the client side of the handshake before the server
    * judges the client's empty certificate, so the refusal arrives as an alert
    * on the first read.
    */
  def refusalWithoutCertificate(
      port: Int,
      trust: TrustManager
  ): Either[String, String] =
    try
      Using.resource(openSocket(port, trust, keyManagers = Array.empty)) {
        socket =>
          val firstByte = socket.getInputStream.read()
          Right(s"the edge spoke first ($firstByte) instead of refusing")
      }
    catch
      case _: SocketTimeoutException =>
        Right(s"the edge kept the connection open for $ReadTimeoutMillis ms")
      case e: IOException => Left(RelayClient.describeFailure(e))

  /** An HTTP request under the HTTPS host name check that the JDK HttpClient
    * enables: the response line, or why the handshake failed.
    */
  def requestUnderHostnameCheck(
      port: Int,
      trust: TrustManager,
      keyManagers: Array[KeyManager]
  ): Either[String, String] =
    try
      Using.resource(openSocket(port, trust, keyManagers)) { socket =>
        val parameters = socket.getSSLParameters
        parameters.setEndpointIdentificationAlgorithm("HTTPS")
        socket.setSSLParameters(parameters)
        socket.getOutputStream.write(
          s"GET / HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".getBytes(
            StandardCharsets.UTF_8
          )
        )
        val reader = BufferedReader(
          InputStreamReader(socket.getInputStream, StandardCharsets.UTF_8)
        )
        Option(reader.readLine())
          .toRight("the edge closed the connection without an answer")
      }
    catch case e: IOException => Left(RelayClient.describeFailure(e))

  /** The same pin check presented to JSSE as a plain X509TrustManager, which
    * JSSE wraps with its own checks.
    */
  def plain(trust: PinningTrustManager): X509TrustManager = PlainTrustManager(
    trust
  )

  private def openSocket(
      port: Int,
      trust: TrustManager,
      keyManagers: Array[KeyManager]
  ): SSLSocket =
    val context = SSLContext.getInstance("TLS")
    context.init(keyManagers, Array(trust), null)
    context.getSocketFactory.createSocket("127.0.0.1", port) match
      case socket: SSLSocket =>
        socket.setSoTimeout(ReadTimeoutMillis)
        socket
      case other =>
        throw IllegalStateException(
          s"expected an SSLSocket, got ${other.getClass}"
        )

  private final class PlainTrustManager(delegate: PinningTrustManager)
      extends X509TrustManager:
    override def checkServerTrusted(
        chain: Array[X509Certificate],
        authType: String
    ): Unit =
      delegate.checkServerTrusted(chain, authType)

    override def checkClientTrusted(
        chain: Array[X509Certificate],
        authType: String
    ): Unit =
      delegate.checkClientTrusted(chain, authType)

    override def getAcceptedIssuers: Array[X509Certificate] =
      delegate.getAcceptedIssuers
