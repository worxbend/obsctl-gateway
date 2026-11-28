package com.worxbend.obsctl.spikes.t03

import wvlet.uni.http.{Http, Request, WebSocketContext, WebSocketHandler}

import scala.concurrent.duration.DurationInt
import scala.concurrent.{Await, Promise}
import scala.util.control.NonFatal

/** Uni's JVM WebSocket client, which takes its TLS settings from the JVM
  * default `SSLContext`.
  */
object RelayClient:
  private val ConnectTimeoutMillis = 5000L
  private val ReportTimeout = 5.seconds

  /** The header report the server sends after the upgrade, or why the
    * connection failed.
    */
  def fetchReport(
      uri: String,
      sentHeaders: Seq[(String, String)]
  ): Either[String, String] =
    val report = Promise[String]()
    val request = sentHeaders.foldLeft(Request.get(uri)) {
      case (request, (name, value)) =>
        request.addHeader(name, value)
    }
    try
      val ctx = Http.webSocketClient
        .withConnectTimeoutMillis(ConnectTimeoutMillis)
        .connect(request, ReportReceiver(report))
        .await
      try Right(Await.result(report.future, ReportTimeout))
      finally ctx.close()
    catch case NonFatal(e) => Left(describeFailure(e))

  def describeFailure(error: Throwable): String =
    Iterator
      .iterate(error)(_.getCause)
      .takeWhile(_ != null)
      .map(e => s"${e.getClass.getSimpleName}: ${e.getMessage}")
      .mkString(" <- ")

  private final class ReportReceiver(report: Promise[String])
      extends WebSocketHandler:
    override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
      val _ = report.trySuccess(message)

    override def onClose(
        ctx: WebSocketContext,
        statusCode: Int,
        reason: String
    ): Unit =
      val _ = report.tryFailure(
        IllegalStateException(
          s"closed with $statusCode $reason before a report"
        )
      )
