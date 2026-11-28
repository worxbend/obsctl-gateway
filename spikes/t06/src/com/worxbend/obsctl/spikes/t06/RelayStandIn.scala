package com.worxbend.obsctl.spikes.t06

import wvlet.uni.http.{
  Http,
  HttpServer,
  Request,
  Response,
  WebSocketContext,
  WebSocketHandler
}

import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}

/** Stands in for one relay listener behind the edge. Its WebSocket route at `/`
  * reports the edge headers it received, then echoes every text message; any
  * other request is answered 200 with the path it saw. It records how each
  * WebSocket ended, as the relay would see it.
  */
final class RelayStandIn private (
    val name: String,
    server: HttpServer,
    endings: LinkedBlockingQueue[String]
):
  def port: Int = server.localPort

  def nextEnding(timeoutMillis: Long): Option[String] = Option(
    endings.poll(timeoutMillis, TimeUnit.MILLISECONDS)
  )

  def stop(): Unit = server.stop()

object RelayStandIn:
  val ReportedHeaders: Seq[String] =
    Seq("X-Obsctl-Client-Addr", "X-Obsctl-Client-Cert", "X-Forwarded-For")

  def start(name: String): RelayStandIn =
    val endings = LinkedBlockingQueue[String]()
    val server = Http.server
      .withHost("127.0.0.1")
      .withPort(0)
      .withHandler((request: Request) =>
        Response.ok(s"relay $name answered ${request.path}")
      )
      .withWebSocketRoute("/")(_ => ReportAndEcho(endings))
      .start()
    RelayStandIn(name = name, server = server, endings = endings)

  def report(request: Request): String =
    ReportedHeaders
      .map(header =>
        s"$header=${request.headerValues(header).mkString("[", ", ", "]")}"
      )
      .mkString(" ")

  private final class ReportAndEcho(endings: LinkedBlockingQueue[String])
      extends WebSocketHandler:
    override def onOpen(ctx: WebSocketContext): Unit =
      ctx.send(report(ctx.request))
    override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
      ctx.send(message)
    override def onClose(
        ctx: WebSocketContext,
        statusCode: Int,
        reason: String
    ): Unit =
      endings.put(s"close $statusCode '$reason'")
    override def onError(ctx: WebSocketContext, error: Throwable): Unit =
      endings.put(s"error $error")
