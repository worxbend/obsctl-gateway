package com.worxbend.obsctl.e2e

import com.worxbend.obsctl.protocol.tunnel.TunnelProtocol
import java.io.{InputStream, IOException}
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import javax.net.ssl.{SSLContext, SSLSocket}
import scala.annotation.tailrec
import scala.util.control.NonFatal

/** A client WebSocket held open so a test can read the close code Caddy writes on `SIGUSR1`. */
object EdgeSocket:
  val TimeoutMillis: Int = 5000

  private val WebSocketKey = "dGhlIHNhbXBsZSBub25jZQ=="
  private val CloseOpcode  = 0x8
  private val NoStatus     = 1005
  private val MaxFrames    = 64
  private val MaxPayload   = 1048576

  final class Watch private[EdgeSocket] (socket: SSLSocket) extends AutoCloseable:
    def awaitClose(timeoutMillis: Int): Either[String, Int] =
      try
        socket.setSoTimeout(timeoutMillis)
        Right(EdgeSocket.frames(in = socket.getInputStream, remaining = MaxFrames))
      catch case NonFatal(error) => Left(EdgeSocket.describe(error))

    def close(): Unit =
      try socket.close()
      catch case NonFatal(_) => ()

  def open(host: String, port: Int, context: SSLContext): Either[String, Watch] =
    val socket = socketOf(context)
    try
      socket.setSoTimeout(TimeoutMillis)
      socket.connect(new InetSocketAddress(host, port), TimeoutMillis)
      prepare(socket)
      socket.startHandshake()
      send(socket = socket, host = host, port = port)
      expectSwitching(socket)
      Right(Watch(socket))
    catch
      case NonFatal(error) =>
        closeQuietly(socket)
        Left(describe(error))

  private def socketOf(context: SSLContext): SSLSocket =
    context.getSocketFactory.createSocket() match
      case tls: SSLSocket => tls
      case other          => throw IllegalStateException(s"expected an SSLSocket, got ${other.getClass.getName}")

  /** No host-name check: the suite dials an IP, and the relay certificate is pinned rather than named for it. */
  private def prepare(socket: SSLSocket): Unit =
    val parameters = socket.getSSLParameters
    parameters.setEndpointIdentificationAlgorithm(null)
    parameters.setApplicationProtocols(Array("http/1.1"))
    socket.setSSLParameters(parameters)

  private def send(socket: SSLSocket, host: String, port: Int): Unit =
    val text =
      s"GET ${TunnelProtocol.Routes.Client} HTTP/1.1\r\nHost: $host:$port\r\n" +
        s"Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: $WebSocketKey\r\n" +
        "Sec-WebSocket-Version: 13\r\n\r\n"
    socket.getOutputStream.write(text.getBytes(StandardCharsets.UTF_8))
    socket.getOutputStream.flush()

  private def expectSwitching(socket: SSLSocket): Unit =
    val status = readLine(socket)
    if !status.contains(" 101 ") then throw IOException("the edge did not switch protocols")
    drainHeaders(socket)

  @tailrec
  private def drainHeaders(socket: SSLSocket): Unit =
    if readLine(socket).nonEmpty then drainHeaders(socket)

  private def readLine(socket: SSLSocket): String =
    val in      = socket.getInputStream
    val builder = new StringBuilder
    var next    = in.read()
    while next >= 0 && next != '\n' do
      if next != '\r' then builder.append(next.toChar): Unit
      next = in.read()
    builder.toString

  @tailrec
  private def frames(in: InputStream, remaining: Int): Int =
    if remaining <= 0 then throw IOException("the WebSocket sent no close frame")
    else
      val opcode  = readByte(in) & 0x0f
      val payload = readFully(in = in, buffer = new Array[Byte](payloadLength(in)), offset = 0)
      if opcode == CloseOpcode then closeCode(payload)
      else frames(in = in, remaining = remaining - 1)

  private def payloadLength(in: InputStream): Int =
    val second = readByte(in)
    if (second & 0x80) != 0 then throw IOException("the server masked a WebSocket frame")
    else
      (second & 0x7f) match
        case 127    => throw IOException("a WebSocket frame was too large")
        case 126    => extendedLength(in)
        case length => length

  private def extendedLength(in: InputStream): Int =
    val length = (readByte(in) << 8) | readByte(in)
    if length > MaxPayload then throw IOException("a WebSocket frame was too large")
    else length

  private def closeCode(payload: Array[Byte]): Int =
    if payload.length < 2 then NoStatus
    else ((payload(0) & 0xff) << 8) | (payload(1) & 0xff)

  @tailrec
  private def readFully(in: InputStream, buffer: Array[Byte], offset: Int): Array[Byte] =
    if offset >= buffer.length then buffer
    else
      val count = in.read(buffer, offset, buffer.length - offset)
      if count < 0 then throw IOException("the socket closed before a WebSocket close frame")
      else readFully(in = in, buffer = buffer, offset = offset + count)

  private def readByte(in: InputStream): Int =
    val next = in.read()
    if next < 0 then throw IOException("the socket closed before a WebSocket close frame")
    else next

  private def closeQuietly(socket: SSLSocket): Unit =
    try socket.close()
    catch case NonFatal(_) => ()

  private def describe(error: Throwable): String =
    Option(error.getMessage).filterNot(_.isBlank).getOrElse(error.getClass.getSimpleName)
