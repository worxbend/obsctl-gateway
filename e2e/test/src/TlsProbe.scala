package com.worxbend.obsctl.e2e

import com.worxbend.obsctl.kernel.CertificateFingerprint
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import javax.net.ssl.{SSLContext, SSLSocket}
import scala.util.control.NonFatal

/** One TLS handshake, or one HTTP/1.1 upgrade, against an edge or the relay behind it. */
object TlsProbe:
  val TimeoutMillis: Int = 5000

  private val WebSocketKey = "dGhlIHNhbXBsZSBub25jZQ=="

  /** The leaf the edge presented. The caller supplies a new `SSLContext`: JSSE skips the trust manager on a resume. */
  def presented(host: String, port: Int, context: SSLContext): Either[String, CertificateFingerprint] =
    val socket = open(context = context)
    try
      socket.setSoTimeout(TimeoutMillis)
      socket.connect(new InetSocketAddress(host, port), TimeoutMillis)
      prepare(socket = socket)
      socket.startHandshake()
      certificate(socket = socket)
    catch case NonFatal(error) => Left(describe(error = error))
    finally socket.close()

  def handshake(host: String, port: Int, context: SSLContext): Either[String, Unit] =
    val socket = open(context = context)
    try
      socket.setSoTimeout(TimeoutMillis)
      socket.connect(new InetSocketAddress(host, port), TimeoutMillis)
      prepare(socket = socket)
      socket.startHandshake()
      Right(())
    catch case NonFatal(error) => Left(describe(error = error))
    finally socket.close()

  def upgrade(
    host:    String,
    port:    Int,
    context: SSLContext,
    path:    String,
    headers: Seq[(String, String)],
  ): Either[String, Int] =
    val socket = open(context = context)
    try
      socket.setSoTimeout(TimeoutMillis)
      socket.connect(new InetSocketAddress(host, port), TimeoutMillis)
      prepare(socket = socket)
      socket.startHandshake()
      send(socket     = socket, host = host, port = port, path = path, headers = headers)
      statusCode(line = readLine(socket = socket))
    catch case NonFatal(error) => Left(describe(error = error))
    finally socket.close()

  /** Plain HTTP, for `ws://` and for a caller that reaches the relay with no TLS. */
  def plainUpgrade(host: String, port: Int, path: String, headers: Seq[(String, String)]): Either[String, Int] =
    val socket = new Socket()
    try
      socket.setSoTimeout(TimeoutMillis)
      socket.connect(new InetSocketAddress(host, port), TimeoutMillis)
      send(socket     = socket, host = host, port = port, path = path, headers = headers)
      statusCode(line = readLine(socket = socket))
    catch case NonFatal(error) => Left(describe(error = error))
    finally socket.close()

  private def open(context: SSLContext): SSLSocket =
    context.getSocketFactory.createSocket() match
      case tls: SSLSocket => tls
      case other          => throw IllegalStateException(s"expected an SSLSocket, got ${other.getClass.getName}")

  /** HTTP/1.1 so the status line is one line. No host-name check: the relay certificate is pinned, not named for this IP. */
  private def prepare(socket: SSLSocket): Unit =
    val parameters = socket.getSSLParameters
    parameters.setEndpointIdentificationAlgorithm(null)
    parameters.setApplicationProtocols(Array("http/1.1"))
    socket.setSSLParameters(parameters)

  private def send(socket: Socket, host: String, port: Int, path: String, headers: Seq[(String, String)]): Unit =
    val extra = headers.map { (name, value) => s"$name: $value\r\n" }.mkString
    val text  =
      s"GET $path HTTP/1.1\r\nHost: $host:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
        s"Sec-WebSocket-Key: $WebSocketKey\r\nSec-WebSocket-Version: 13\r\n" +
        extra +
        "\r\n"
    socket.getOutputStream.write(text.getBytes(StandardCharsets.UTF_8))
    socket.getOutputStream.flush()

  private def readLine(socket: Socket): String =
    val in      = socket.getInputStream
    val builder = new StringBuilder
    var next    = in.read()
    while next >= 0 && next != '\n' do
      if next != '\r' then builder.append(next.toChar): Unit
      next = in.read()
    builder.toString

  private def certificate(socket: SSLSocket): Either[String, CertificateFingerprint] =
    socket.getSession.getPeerCertificates.headOption match
      case Some(seen: X509Certificate) => Right(CertificateFingerprint.of(seen))
      case _                           => Left("the relay presented no certificate")

  private def statusCode(line: String): Either[String, Int] =
    line.split(" ", 3) match
      case Array(_, code, _*) => code.toIntOption.toRight(s"no status in '$line'")
      case _                  => Left(s"no status in '$line'")

  private def describe(error: Throwable): String =
    Iterator
      .unfold(Option(error)) {
        case None        => None
        case Some(cause) =>
          val next = Option(cause.getCause).filterNot(_ == cause)
          Some((text(cause), next))
      }
      .mkString(" | ")

  private def text(error: Throwable): String =
    Option(error.getMessage).filterNot(_.isBlank).getOrElse(error.getClass.getSimpleName)
