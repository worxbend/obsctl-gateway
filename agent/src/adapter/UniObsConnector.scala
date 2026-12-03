package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.domain.{ObsConnector, ObsFrameSink, ObsPipe, ObsSessionRequest, ObsSight}
import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.tunnel.{ObsStatus, SessionFailure}
import scala.concurrent.duration.FiniteDuration
import wvlet.uni.http.{Http, WebSocketClient}

/** Reaches OBS at `url` with Uni's WebSocket client. `timeout` bounds each `open` and `probe` from connect to the end of
  * the handshake. The password is used only for the challenge response and never leaves this host (SPEC 5).
  *
  * Uni's client queues what `send` is given without blocking (F19); bounding that queue is the session's job.
  *
  * Uni builds one shared `java.net.http` client at the process's first WebSocket connection, and that client keeps the
  * default `SSLContext` of that moment (F14, F17). This plain ws:// connection may be the agent's first, so the agent
  * must install its pinning `SSLContext` before the first `probe()` or `open`.
  */
final class UniObsConnector(url: String, password: Sensitive[String], timeout: FiniteDuration) extends ObsConnector:
  private val client: WebSocketClient = Http.webSocketClient.withConnectTimeoutMillis(timeout.toMillis)

  def open(request: ObsSessionRequest, sink: ObsFrameSink): Either[SessionFailure, ObsPipe] =
    val socket = connect(firstStep = ObsClientHandshake.session(request = request, password = password), sink = sink)
    socket.await(timeout = timeout).map(negotiated => SocketPipe(socket = socket, negotiatedRpcVersion = negotiated))

  def watch(sink: ObsFrameSink): Either[SessionFailure, ObsSight] =
    val socket = connect(firstStep = ObsClientHandshake.watch(password = password), sink = sink)
    socket.await(timeout = timeout).map { status =>
      val negotiated = status.rpcVersion.getOrElse(1)
      ObsSight(status = status, pipe = SocketPipe(socket = socket, negotiatedRpcVersion = negotiated))
    }

  def probe(): ObsStatus =
    val socket = connect(firstStep = ObsClientHandshake.probe, sink = UniObsConnector.IgnoredFrames)
    socket.await(timeout = timeout) match
      case Right(status) =>
        socket.close(code = UniObsConnector.NormalClosure, reason = "probe done")
        status
      case Left(_) => ObsClientHandshake.Unreachable

  private def connect[A](firstStep: String => HandshakeStep[A], sink: ObsFrameSink): ObsSocket[A] =
    val socket = ObsSocket(firstStep = firstStep, sink = sink)
    // `run` rethrows a failure it is handed, on the caller's thread when the connect fails at once; the failure becomes
    // the socket's result here instead.
    client.connect(url, socket).transform(_.failed.foreach(_ => socket.connectFailed())).run(_ => ()): Unit
    socket

object UniObsConnector:
  private val NormalClosure = 1000

  /** The probe leaves right after Hello; nothing it might still receive matters. */
  private object IgnoredFrames extends ObsFrameSink:
    def received(frame: String): Unit = ()

    def closed(code: Int, reason: String): Unit = ()

final private class SocketPipe(socket: ObsSocket[?], val negotiatedRpcVersion: Int) extends ObsPipe:
  def send(frame: String): Unit = socket.send(frame = frame)

  def queuedBytes: Long = socket.queuedBytes

  def close(code: Int, reason: String): Unit = socket.close(code = code, reason = reason)
