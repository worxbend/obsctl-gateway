package com.worxbend.obsctl.spikes.t07

import wvlet.uni.http.{Http, HttpServer, WebSocketContext, WebSocketHandler}

/** Stands in for the relay: a WebSocket route at `/` that sends back the
  * certificate header values it received.
  */
object HeaderReportServer:
  val CertificateHeader = "X-Obsctl-Client-Cert"

  def start(): HttpServer =
    Http.server
      .withPort(0)
      .withWebSocketRoute("/")(_ => ReportHeaders())
      .start()

  private final class ReportHeaders extends WebSocketHandler:
    override def onOpen(ctx: WebSocketContext): Unit =
      ctx.send(
        ctx.request.headerValues(CertificateHeader).mkString("[", ", ", "]")
      )
