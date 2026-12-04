package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.protocol.tunnel.TunnelProtocol
import com.worxbend.obsctl.relay.application.AgentControl
import com.worxbend.obsctl.relay.domain.{PlainDoor, RelayConfig, RelayConfigSource}
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import scala.util.control.NonFatal
import wvlet.uni.http.{Http, HttpMethod, HttpServer, HttpServerConfig, HttpStatus, Request, Response}
import wvlet.uni.log.LogSupport

/** The ports the listeners got; a configured port 0 becomes the one the system chose. */
final case class ListenerPorts(plain: Option[Int], tls: Int):
  def description: String =
    s"plain port ${plain.fold("off")(_.toString)}, tls-side port $tls"

/** A listener could not start, usually because its address is taken: the relay cannot run (a failed start). */
final class ListenerFailed(listener: String, host: String, port: Int, cause: Throwable)
    extends RuntimeException(s"cannot listen on $host:$port ($listener listener): ${cause.getMessage}", cause)

/** The plain listener and the TLS-side listener on `listen.host` (SPEC 4.4). Only the TLS-side one has agent routes. */
final class RelayListeners(
  configuration:  RelayConfigSource,
  control:        AgentControl,
  controlRoute:   ControlRoute,
  dataRoute:      DataRoute,
  clientRoute:    ClientRoute,
  tlsClientRoute: TlsClientRoute,
) extends PlainDoor
    with LogSupport:
  private val running = AtomicReference[Option[RunningListeners]](None)

  def ports: Option[ListenerPorts] = running.get().map(_.ports)

  def start(): Unit =
    val config = configuration.current
    val tls    = tlsServer(config = config)
    val plain  =
      try Option.when(config.listen.plain.isEnabled)(plainServer(config = config))
      catch
        case NonFatal(error) =>
          tls.stop()
          throw error
    val started = RunningListeners(plain = plain, tls = tls)
    running.set(Some(started))
    info(s"listening on ${config.listen.host}: ${started.ports.description}")

  /** Stops the plain listener and forgets it, so `/healthz` follows whether it is still up. A second stop is safe. */
  def stopPlain(): Unit =
    stoppedPlain().foreach { server =>
      SocketClose.awaitPending()
      server.stop()
    }

  /** Binds the plain listener again when a reload turns it back on. The port is the one the running snapshot kept. */
  def startPlain(): Unit =
    if configuration.current.listen.plain.isEnabled then bindPlain()

  @tailrec
  private def stoppedPlain(): Option[HttpServer] =
    val seen   = running.get()
    val server = seen.flatMap(_.plain)
    if running.compareAndSet(seen, seen.map(_.copy(plain = None))) then server else stoppedPlain()

  @tailrec
  private def bindPlain(): Unit =
    val seen = running.get()
    seen match
      case Some(current) if current.plain.isEmpty =>
        val server = plainServer(config = configuration.current)
        if running.compareAndSet(seen, Some(current.copy(plain = Some(server)))) then ()
        else
          server.stop()
          bindPlain()
      case _ => ()

  def stop(): Unit =
    running.getAndSet(None).foreach { listeners =>
      // Half-closing the TCP socket does not deliver the agent's onClose while the ping timer is armed.
      control.release()
      SocketClose.awaitPending()
      listeners.plain.foreach(_.stop())
      listeners.tls.stop()
      info("both listeners stopped")
    }

  /** No fingerprint: the edge never forwards this path, and the probe runs on the private network (SPEC 4.4). */
  private def health(request: Request): Response =
    if request.method == HttpMethod.GET && request.path == TunnelProtocol.Routes.Health then
      if everyEnabledListenerIsUp then Response(HttpStatus.Ok_200) else Response(HttpStatus.ServiceUnavailable_503)
    else Response(HttpStatus.NotFound_404)

  private def everyEnabledListenerIsUp: Boolean =
    running.get() match
      case Some(listeners) => listeners.tls.isRunning && plainIsUp(listeners = listeners)
      case None            => false

  private def plainIsUp(listeners: RunningListeners): Boolean =
    val plain = configuration.current.listen.plain
    !plain.isEnabled || listeners.plain.exists(_.isRunning)

  private def tlsServer(config: RelayConfig): HttpServer =
    listen(name = "tls-side", port = config.listen.tlsPort, config = config)(
      _.withHandler((request: Request) => health(request = request))
        .withWebSocketRoute(TunnelProtocol.Routes.Control, controlRoute.filter)(controlRoute.handler)
        .withWebSocketRoute(TunnelProtocol.Routes.Data, dataRoute.filter)(dataRoute.handler)
        .withWebSocketRoute(TunnelProtocol.Routes.Client, tlsClientRoute.filter)(tlsClientRoute.handler)
    )

  private def plainServer(config: RelayConfig): HttpServer =
    listen(name = "plain", port = config.listen.plain.port, config = config)(
      _.withWebSocketRoute(TunnelProtocol.Routes.Client, clientRoute.filter)(clientRoute.handler)
    )

  private def listen(name: String, port: Int, config: RelayConfig)(
    routes: HttpServerConfig => HttpServerConfig
  ): HttpServer =
    try routes(listener(name = name, port = port, config = config)).start()
    catch
      case NonFatal(error) =>
        throw ListenerFailed(listener = name, host = config.listen.host, port = port, cause = error)

  // The edge passes on the `Host` the caller dialled, a public IP address, which a server bound to 127.0.0.1 would
  // refuse with 403 (F21). Only the edge reaches these listeners, so the host check guards nothing.
  private def listener(name: String, port: Int, config: RelayConfig): HttpServerConfig =
    Http.server
      .withName(name)
      .withHost(config.listen.host)
      .withPort(port)
      .noHostCheck
      .withShutdownTimeoutMillis(config.limits.shutdownTimeout.toMillis)
      // Ping is per listener. The TLS listener also carries the control channel; a peer that answers those pings is
      // still lost when its Heartbeat stops (F20).
      .withWebSocketPingIntervalMillis(config.limits.pingInterval.toMillis.toInt)
      // Both are fixed when the listener starts (F19). The reader stores these as a positive Int number of bytes or
      // milliseconds, so the write timeout fits the Int the server takes.
      .withWebSocketMaxFrameSize(config.limits.maxMessageBytes)
      .withWriteTimeoutMillis(config.limits.writeTimeout.toMillis.toInt)

final private case class RunningListeners(plain: Option[HttpServer], tls: HttpServer):
  def ports: ListenerPorts = ListenerPorts(plain = plain.map(_.localPort), tls = tls.localPort)
