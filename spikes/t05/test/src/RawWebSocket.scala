package com.worxbend.obsctl.spikes.t05

import java.io.{BufferedInputStream, DataInputStream, InputStream}
import java.net.{InetSocketAddress, ServerSocket, Socket}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

final case class RawFrame(opcode: Int, payload: Array[Byte]):
  def closeCode: Int =
    ((payload(0) & 0xff) << 8) | (payload(1) & 0xff)

  def closeReason: String =
    String(payload, 2, payload.length - 2, StandardCharsets.UTF_8)

/** What a raw client sends in its upgrade request. */
final case class UpgradeRequest(
    port: Int,
    path: String,
    host: String,
    headers: Seq[(String, String)]
):
  def withHost(host: String): UpgradeRequest = copy(host = host)

  def withHeader(name: String, value: String): UpgradeRequest =
    copy(headers = headers :+ (name -> value))

object UpgradeRequest:
  def to(port: Int, path: String): UpgradeRequest =
    UpgradeRequest(
      port = port,
      path = path,
      host = s"127.0.0.1:${port}",
      headers = Nil
    )

/** A WebSocket client written on a plain socket, so a test can send any Host
  * header, stop reading, ignore pings, or write frames Uni's client would not.
  */
final class RawWebSocket private (
    socket: Socket,
    in: DataInputStream,
    val status: Int
):
  def sendText(text: String): Unit =
    sendFrame(
      opcode = RawWebSocket.OpText,
      payload = text.getBytes(StandardCharsets.UTF_8),
      isFinal = true
    )

  /** Masks with an all-zero key, which leaves the payload unchanged. */
  def sendFrame(opcode: Int, payload: Array[Byte], isFinal: Boolean): Unit =
    val finBit = if isFinal then 0x80 else 0
    val header = ByteBuffer.allocate(14)
    header.put((finBit | opcode).toByte)
    if payload.length < 126 then header.put((0x80 | payload.length).toByte)
    else if payload.length < 65536 then
      header.put((0x80 | 126).toByte).putShort(payload.length.toShort)
    else header.put((0x80 | 127).toByte).putLong(payload.length.toLong)
    header.putInt(0)
    val out = socket.getOutputStream
    out.write(header.array(), 0, header.position())
    out.write(payload)
    out.flush()

  def readFrame(): RawFrame = RawWebSocket.readFrame(in)

  /** The first close frame, skipping data and ping frames. */
  def readUntilClose(): RawFrame =
    RawWebSocket.firstClose(() => readFrame())

  def close(): Unit = socket.close()

object RawWebSocket:
  val OpContinuation = 0x0
  val OpText = 0x1
  val OpClose = 0x8
  val OpPing = 0x9
  val OpPong = 0xa

  private val SampleKey = "dGhlIHNhbXBsZSBub25jZQ=="

  def open(request: UpgradeRequest): RawWebSocket =
    openWithReceiveBuffer(request = request, receiveBufferBytes = 0)

  /** A receive buffer above 0 is set before connecting, to fill it sooner. */
  def openWithReceiveBuffer(
      request: UpgradeRequest,
      receiveBufferBytes: Int
  ): RawWebSocket =
    val socket = Socket()
    if receiveBufferBytes > 0 then
      socket.setReceiveBufferSize(receiveBufferBytes)
    socket.connect(InetSocketAddress("127.0.0.1", request.port))
    socket.setSoTimeout(Loopback.TimeoutMillis.toInt * 10)
    val extra = request.headers.map((name, value) => s"${name}: ${value}\r\n")
    val head = s"GET ${request.path} HTTP/1.1\r\nHost: ${request.host}\r\n" +
      "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
      s"Sec-WebSocket-Key: ${SampleKey}\r\nSec-WebSocket-Version: 13\r\n" +
      extra.mkString + "\r\n"
    socket.getOutputStream.write(head.getBytes(StandardCharsets.ISO_8859_1))
    val in = DataInputStream(BufferedInputStream(socket.getInputStream))
    val statusLine = readHead(in).linesIterator.next()
    RawWebSocket(
      socket = socket,
      in = in,
      status = statusLine.split(' ')(1).toInt
    )

  /** One frame from either side; a client's frames arrive masked. */
  def readFrame(in: DataInputStream): RawFrame =
    val first = in.readUnsignedByte()
    val second = in.readUnsignedByte()
    val length = second & 0x7f match
      case 126 => in.readUnsignedShort().toLong
      case 127 => in.readLong()
      case n   => n.toLong
    val mask =
      if (second & 0x80) != 0 then in.readNBytes(4) else Array[Byte](0, 0, 0, 0)
    val payload = new Array[Byte](length.toInt)
    in.readFully(payload)
    payload.indices.foreach(i => payload(i) = (payload(i) ^ mask(i % 4)).toByte)
    RawFrame(opcode = first & 0x0f, payload = payload)

  /** The first close frame `next` yields, skipping data and ping frames. */
  def firstClose(next: () => RawFrame): RawFrame =
    Iterator
      .continually(next())
      .find(_.opcode == OpClose)
      .getOrElse(throw AssertionError("no close frame"))

  /** Reads up to the blank line that ends an HTTP head, and no further. */
  def readHead(in: InputStream): String =
    val head = StringBuilder()
    while !head.endsWith("\r\n\r\n") do
      val b = in.read()
      if b < 0 then throw AssertionError(s"stream ended in the head: ${head}")
      head.append(b.toChar)
    head.toString

  def acceptKey(key: String): String =
    val digest = MessageDigest
      .getInstance("SHA-1")
      .digest(
        (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(
          StandardCharsets.ISO_8859_1
        )
      )
    Base64.getEncoder.encodeToString(digest)

/** A WebSocket server that completes one handshake and then never answers, and
  * reads only when a test asks, to see what Uni's client does when its peer
  * stops reading or stops answering pings.
  */
final class SilentServer private (listener: ServerSocket):
  @volatile private var accepted: Option[Socket] = None

  def port: Int = listener.getLocalPort

  def serveOneHandshake(): Unit =
    val socket = listener.accept()
    accepted = Some(socket)
    val head = RawWebSocket.readHead(socket.getInputStream)
    val key = head.linesIterator
      .collectFirst {
        case line if line.toLowerCase.startsWith("sec-websocket-key:") =>
          line.drop("sec-websocket-key:".length).trim
      }
      .getOrElse(throw AssertionError("no Sec-WebSocket-Key"))
    val response =
      "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n" +
        "Connection: Upgrade\r\n" +
        s"Sec-WebSocket-Accept: ${RawWebSocket.acceptKey(key)}\r\n\r\n"
    socket.getOutputStream.write(response.getBytes(StandardCharsets.ISO_8859_1))

  /** Reads what the client sent after the handshake, for a test that wants to
    * see it.
    */
  def readFrame(): RawFrame =
    val socket = accepted.getOrElse(throw AssertionError("no handshake yet"))
    socket.setSoTimeout(Loopback.TimeoutMillis.toInt)
    RawWebSocket.readFrame(DataInputStream(socket.getInputStream))

  /** The first close frame the client sent, skipping data frames. */
  def readUntilClose(): RawFrame =
    RawWebSocket.firstClose(() => readFrame())

  def close(): Unit =
    accepted.foreach(_.close())
    listener.close()

object SilentServer:
  def open(receiveBufferBytes: Int): SilentServer =
    val listener = ServerSocket()
    listener.setReceiveBufferSize(receiveBufferBytes)
    listener.bind(InetSocketAddress("127.0.0.1", 0))
    SilentServer(listener)
