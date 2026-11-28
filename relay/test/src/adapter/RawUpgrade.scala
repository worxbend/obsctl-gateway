package com.worxbend.obsctl.relay.adapter

import java.io.{BufferedReader, InputStreamReader}
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets.ISO_8859_1
import scala.util.Using

/** An upgrade request written on a plain socket, so a test can repeat a header or send any `Host`; Uni's client cannot.
  */
object RawUpgrade:
  private val TimeoutMillis = 5000
  private val SampleKey     = "dGhlIHNhbXBsZSBub25jZQ=="

  /** The status the listener answers; on 101 the socket is closed right after. */
  def status(port: Int, path: String, host: String, headers: Seq[(String, String)]): Int =
    Using.resource(Socket()) { socket =>
      socket.connect(InetSocketAddress("127.0.0.1", port), TimeoutMillis)
      socket.setSoTimeout(TimeoutMillis)
      val extra = headers.map((name, value) => s"$name: $value\r\n").mkString
      val head  = s"GET $path HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
        s"Sec-WebSocket-Key: $SampleKey\r\nSec-WebSocket-Version: 13\r\n$extra\r\n"
      socket.getOutputStream.write(head.getBytes(ISO_8859_1))
      val statusLine = BufferedReader(InputStreamReader(socket.getInputStream, ISO_8859_1)).readLine()
      statusLine.split(' ')(1).toInt
    }

  def status(port: Int, path: String, headers: Seq[(String, String)]): Int =
    status(port = port, path = path, host = s"127.0.0.1:$port", headers = headers)
