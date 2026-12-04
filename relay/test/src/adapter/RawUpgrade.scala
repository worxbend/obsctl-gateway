package com.worxbend.obsctl.relay.adapter

import java.io.{BufferedInputStream, DataInputStream, InputStream}
import java.net.{InetSocketAddress, Socket}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import scala.util.Using

/** An upgrade request written on a plain socket, so a test can repeat a header, send any `Host` or read the response
  * head; Uni's client cannot.
  */
object RawUpgrade:
  private val TimeoutMillis = 5000
  private val SampleKey     = "dGhlIHNhbXBsZSBub25jZQ=="

  /** The status the listener answers; on 101 the socket is closed right after. */
  def status(port: Int, path: String, host: String, headers: Seq[(String, String)]): Int =
    Using.resource(open(port = port, path = path, host = host, headers = headers))(_.status)

  def status(port: Int, path: String, headers: Seq[(String, String)]): Int =
    status(port = port, path = path, host = s"127.0.0.1:$port", headers = headers)

  def open(port: Int, path: String, headers: Seq[(String, String)]): RawClient =
    open(port = port, path = path, host = s"127.0.0.1:$port", headers = headers)

  /** `receiveBufferBytes` is set before connect, so a peer that stops reading fills its window quickly. */
  def open(port: Int, path: String, headers: Seq[(String, String)], receiveBufferBytes: Int): RawClient =
    open(
      port               = port,
      path               = path,
      host               = s"127.0.0.1:$port",
      headers            = headers,
      receiveBufferBytes = Some(receiveBufferBytes),
    )

  def open(port: Int, path: String, host: String, headers: Seq[(String, String)]): RawClient =
    open(port = port, path = path, host = host, headers = headers, receiveBufferBytes = None)

  private def open(
    port:               Int,
    path:               String,
    host:               String,
    headers:            Seq[(String, String)],
    receiveBufferBytes: Option[Int],
  ): RawClient =
    val socket = Socket()
    receiveBufferBytes.foreach(socket.setReceiveBufferSize)
    socket.connect(InetSocketAddress("127.0.0.1", port), TimeoutMillis)
    socket.setSoTimeout(TimeoutMillis)
    val extra = headers.map((name, value) => s"$name: $value\r\n").mkString
    val head  = s"GET $path HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
      s"Sec-WebSocket-Key: $SampleKey\r\nSec-WebSocket-Version: 13\r\n$extra\r\n"
    socket.getOutputStream.write(head.getBytes(ISO_8859_1))
    val in    = DataInputStream(BufferedInputStream(socket.getInputStream))
    val lines = readHead(in = in).split("\r\n").toList
    RawClient(
      socket   = socket,
      in       = in,
      status   = lines.head.split(' ')(1).toInt,
      response = lines.tail.map(line => line.split(":", 2)).collect { case Array(name, value) =>
        name.trim -> value.trim
      },
    )

  /** Reads up to the blank line that ends an HTTP head, and no further. */
  private def readHead(in: InputStream): String =
    val head = StringBuilder()
    while !head.endsWith("\r\n\r\n") do
      val byte = in.read()
      if byte < 0 then throw AssertionError(s"the stream ended in the head: $head")
      head.append(byte.toChar)
    head.toString

/** The client end of a raw upgrade: its response head and, after 101, unfragmented text and close frames. */
final class RawClient(socket: Socket, in: DataInputStream, val status: Int, val response: Seq[(String, String)])
    extends AutoCloseable:
  def hasHeader(name: String): Boolean = response.exists((found, _) => found.equalsIgnoreCase(name))

  /** A client's frame is masked; an all-zero mask leaves the payload as it is. */
  def sendText(text: String): Unit =
    val payload = text.getBytes(UTF_8)
    val header  = ByteBuffer.allocate(14)
    header.put((0x80 | RawClient.OpText).toByte)
    if payload.length < 126 then header.put((0x80 | payload.length).toByte)
    else header.put((0x80 | 126).toByte).putShort(payload.length.toShort)
    header.putInt(0)
    val out = socket.getOutputStream
    out.write(header.array(), 0, header.position())
    out.write(payload)
    out.flush()

  def nextText(): String =
    val (opcode, payload) = readFrame()
    if opcode != RawClient.OpText then throw AssertionError(s"expected a text frame, got opcode $opcode")
    String(payload, UTF_8)

  /** The close frame the relay sends next. `timeoutMillis` starts now, not when the socket connected. */
  def awaitCloseWithin(timeoutMillis: Int): Closed =
    socket.setSoTimeout(timeoutMillis)
    awaitClose()

  /** The close frame the relay sends next, skipping text frames. */
  def awaitClose(): Closed =
    Iterator
      .continually(readFrame())
      .collectFirst {
        case (RawClient.OpClose, payload) =>
          Closed(
            code   = ((payload(0) & 0xff) << 8) | (payload(1) & 0xff),
            reason = String(payload, 2, payload.length - 2, UTF_8),
          )
      }
      .getOrElse(throw AssertionError("no close frame"))

  /** Whether nothing arrives within `millis`: a frame the relay must hold back has not come. */
  def isQuietFor(millis: Long): Boolean =
    Thread.sleep(millis)
    in.available() == 0

  /** Reads until the peer drops the socket. A stalled write ends as EOF or a reset, not a close frame (F19). */
  def awaitEnd(timeoutMillis: Int): Unit =
    socket.setSoTimeout(timeoutMillis)
    try
      while in.read() >= 0 do ()
    catch
      case _: java.net.SocketTimeoutException =>
        throw AssertionError(s"the peer was still open after ${timeoutMillis}ms")
      case _: java.net.SocketException => ()

  def close(): Unit = socket.close()

  // Server frames are unmasked and, from Uni, never longer than a test needs here.
  private def readFrame(): (Int, Array[Byte]) =
    val first  = in.readUnsignedByte()
    val length = in.readUnsignedByte() & 0x7f match
      case 126    => in.readUnsignedShort()
      case 127    => in.readLong().toInt
      case length => length
    val payload = in.readNBytes(length)
    (first & 0x0f, payload)

object RawClient:
  private val OpText  = 0x1
  private val OpClose = 0x8
