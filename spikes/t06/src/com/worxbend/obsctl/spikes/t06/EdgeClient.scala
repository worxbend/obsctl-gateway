package com.worxbend.obsctl.spikes.t06

import java.io.{
  ByteArrayOutputStream,
  EOFException,
  IOException,
  InputStream,
  OutputStream
}
import java.net.{InetAddress, InetSocketAddress, Socket, SocketTimeoutException}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.{KeyManager, SSLContext, SSLSocket}
import scala.util.Using

/** One door of the edge as a client sees it, on raw sockets so that the source
  * address and every byte on the wire are under the spike's control: TCP from a
  * chosen loopback address, plus TLS (no SNI, as when dialling an IP address)
  * on the TLS door.
  */
final class Door private (val name: String, port: Int, tls: Option[SSLContext]):
  def connect(source: InetAddress): Socket =
    val tcp = Socket()
    tcp.setSoTimeout(Door.ReadTimeoutMillis)
    tcp.bind(InetSocketAddress(source, 0))
    tcp.connect(InetSocketAddress(Door.Edge, port), Door.ReadTimeoutMillis)
    tls.fold(tcp) { context =>
      context.getSocketFactory.createSocket(
        tcp,
        Door.Edge.getHostAddress,
        port,
        true
      ) match
        case socket: SSLSocket =>
          socket.startHandshake()
          socket
        case other =>
          throw IllegalStateException(
            s"expected an SSLSocket, got ${other.getClass}"
          )
    }

  def hostHeader: String = s"${Door.Edge.getHostAddress}:$port"

object Door:
  val Edge: InetAddress = InetAddress.getByName("127.0.0.1")
  private val ReadTimeoutMillis = 5000

  def plain(port: Int): Door =
    Door(name = "plain door", port = port, tls = None)

  def tls(
      port: Int,
      keyManagers: Array[KeyManager],
      trust: PinnedServerTrust
  ): Door =
    val context = SSLContext.getInstance("TLS")
    context.init(keyManagers, Array(trust), null)
    Door(name = "TLS door", port = port, tls = Some(context))

/** What a client reads from an open WebSocket within a wait. */
enum PeerObservation:
  case Message(text: String)
  case CloseFrame(code: Int, reason: String)
  case EndOfStream
  case ConnectionError(error: String)
  case Silence(waitedMillis: Int)

final case class HttpAnswer(statusLine: String, body: String):
  override def toString: String = s"$statusLine | body '$body'"

object EdgeClient:
  private val random = SecureRandom()

  /** The leaf certificate the TLS door presents to a fresh handshake (no
    * session to resume).
    */
  def presentedCertificate(
      door: Door,
      source: InetAddress
  ): Either[String, Fingerprint] =
    attempt(Using.resource(door.connect(source)) {
      case socket: SSLSocket =>
        socket.getSession.getPeerCertificates.headOption match
          case Some(leaf: X509Certificate) => Fingerprint.of(leaf)
          case other => throw IllegalStateException(s"no X.509 leaf: $other")
      case plain =>
        throw IllegalStateException(s"not a TLS socket: ${plain.getClass}")
    })

  def get(
      door: Door,
      source: InetAddress,
      target: String
  ): Either[String, HttpAnswer] =
    attempt(Using.resource(door.connect(source)) { socket =>
      writeHead(
        socket.getOutputStream,
        door = door,
        target = target,
        headers = Seq("Connection" -> "close")
      )
      val in = socket.getInputStream
      val (statusLine, headers) = readHead(in)
      val body = headers
        .collectFirst {
          case (name, value) if name.equalsIgnoreCase("Content-Length") =>
            value.toInt
        }
        .fold(in.readAllBytes())(length => in.readNBytes(length))
      HttpAnswer(statusLine = statusLine, body = String(body, UTF_8))
    })

  def describe(error: Throwable): String =
    Iterator
      .iterate(error)(_.getCause)
      .takeWhile(_ != null)
      .map(e => s"${e.getClass.getSimpleName}: ${e.getMessage}")
      .mkString(" <- ")

  private[t06] def attempt[A](body: => A): Either[String, A] =
    try Right(body)
    catch case e: IOException => Left(describe(e))

  private[t06] def writeHead(
      out: OutputStream,
      door: Door,
      target: String,
      headers: Seq[(String, String)]
  ): Unit =
    val lines =
      s"GET $target HTTP/1.1" +: s"Host: ${door.hostHeader}" +: headers.map(
        (name, value) => s"$name: $value"
      )
    out.write(lines.mkString("", "\r\n", "\r\n\r\n").getBytes(ISO_8859_1))
    out.flush()

  private[t06] def readHead(in: InputStream): (String, Seq[(String, String)]) =
    val statusLine = readLine(in)
    val headers = Iterator
      .continually(readLine(in))
      .takeWhile(_.nonEmpty)
      .map(line => line.splitAt(line.indexOf(':')))
      .map((name, rest) => name -> rest.drop(1).trim)
      .toList
    (statusLine, headers)

  private[t06] def newKey(): String =
    val bytes = new Array[Byte](16)
    random.nextBytes(bytes)
    Base64.getEncoder.encodeToString(bytes)

  private[t06] def nextMask(): Array[Byte] =
    val mask = new Array[Byte](4)
    random.nextBytes(mask)
    mask

  private def readLine(in: InputStream): String =
    val line = ByteArrayOutputStream()
    var previous = -1
    var current = in.read()
    while !(previous == '\r' && current == '\n') do
      if current == -1 then
        throw EOFException(
          s"the edge closed the connection after '${line.toString(ISO_8859_1)}'"
        )
      if previous != -1 then line.write(previous)
      previous = current
      current = in.read()
    line.toString(ISO_8859_1)

/** A WebSocket opened by hand: the upgrade request with the caller's headers,
  * then unfragmented frames.
  */
final class RawWebSocket private (socket: Socket):
  private val in = socket.getInputStream
  private val out = socket.getOutputStream

  /** Reads the next data or close frame, skipping pings, for at most
    * `waitMillis`.
    */
  def await(waitMillis: Int): PeerObservation =
    socket.setSoTimeout(waitMillis)
    try nextFrame()
    catch
      case _: SocketTimeoutException =>
        PeerObservation.Silence(waitedMillis = waitMillis)
      case _: EOFException => PeerObservation.EndOfStream
      case e: IOException  =>
        PeerObservation.ConnectionError(error = EdgeClient.describe(e))

  def sendText(text: String): Unit =
    val payload = text.getBytes(UTF_8)
    require(payload.length < 126, "the spike sends short frames only")
    val mask = EdgeClient.nextMask()
    out.write(
      Array[Byte](RawWebSocket.FinText.toByte, (0x80 | payload.length).toByte)
    )
    out.write(mask)
    out.write(
      payload.indices.map(i => (payload(i) ^ mask(i % 4)).toByte).toArray
    )
    out.flush()

  def close(): Unit = socket.close()

  @annotation.tailrec
  private def nextFrame(): PeerObservation =
    val first = readByte()
    val second = readByte()
    val length = (second & 0x7f) match
      case 126   => ByteBuffer.wrap(in.readNBytes(2)).getShort & 0xffff
      case 127   => ByteBuffer.wrap(in.readNBytes(8)).getLong.toInt
      case small => small
    val mask = if (second & 0x80) != 0 then Some(in.readNBytes(4)) else None
    val payload = mask.fold(in.readNBytes(length))(m =>
      in.readNBytes(length).zipWithIndex.map((b, i) => (b ^ m(i % 4)).toByte)
    )
    first & 0x0f match
      case 0x1 => PeerObservation.Message(text = String(payload, UTF_8))
      case 0x8 if payload.length >= 2 =>
        val code = ByteBuffer.wrap(payload, 0, 2).getShort & 0xffff
        PeerObservation.CloseFrame(
          code = code,
          reason = String(payload, 2, payload.length - 2, UTF_8)
        )
      case 0x8 =>
        PeerObservation.CloseFrame(
          code = RawWebSocket.NoStatusReceived,
          reason = ""
        )
      case _ => nextFrame()

  private def readByte(): Int =
    val byte = in.read()
    if byte == -1 then throw EOFException("end of stream") else byte

object RawWebSocket:
  private val FinText = 0x81
  // RFC 6455 7.4.1: the code a peer reports for a close frame without a status.
  private val NoStatusReceived = 1005

  /** Upgrades `/` and returns the socket with the status line, or why the
    * upgrade failed.
    */
  def open(
      door: Door,
      source: InetAddress,
      headers: Seq[(String, String)]
  ): Either[String, (RawWebSocket, String)] =
    EdgeClient.attempt {
      val socket = door.connect(source)
      try
        val upgrade = Seq(
          "Upgrade" -> "websocket",
          "Connection" -> "Upgrade",
          "Sec-WebSocket-Key" -> EdgeClient.newKey(),
          "Sec-WebSocket-Version" -> "13"
        )
        EdgeClient.writeHead(
          socket.getOutputStream,
          door = door,
          target = "/",
          headers = upgrade ++ headers
        )
        val (statusLine, _) = EdgeClient.readHead(socket.getInputStream)
        if !statusLine.contains(" 101 ") then
          throw IOException(s"no upgrade: $statusLine")
        (RawWebSocket(socket), statusLine)
      catch
        case e: IOException =>
          socket.close()
          throw e
    }
