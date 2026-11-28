package com.worxbend.obsctl.testkit

import java.util.concurrent.{CompletableFuture, LinkedBlockingQueue, TimeUnit}
import wvlet.uni.http.{Http, WebSocketContext, WebSocketHandler}

final case class Closed(code: Int, reason: String)

/** A WebSocket client that sends any frame and records what comes back, for tests that speak the wire directly. */
final class RecordingClient private extends WebSocketHandler:
  private val texts  = LinkedBlockingQueue[String]()
  private val closed = CompletableFuture[Closed]()
  private val opened = CompletableFuture[WebSocketContext]()

  override def onOpen(ctx: WebSocketContext): Unit = opened.complete(ctx): Unit

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit = texts.put(message)

  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
    closed.complete(Closed(code = statusCode, reason = reason)): Unit

  def send(text: String): Unit = opened.get(RecordingClient.TimeoutMillis, TimeUnit.MILLISECONDS).send(text)

  def nextText(): String =
    Option(texts.poll(RecordingClient.TimeoutMillis, TimeUnit.MILLISECONDS))
      .getOrElse(throw AssertionError("no message within the timeout"))

  def awaitClose(): Closed = closed.get(RecordingClient.TimeoutMillis, TimeUnit.MILLISECONDS)

object RecordingClient:
  val TimeoutMillis = 5000L

  def connect(url: String): RecordingClient =
    val client = new RecordingClient
    Http.webSocketClient.connect(url, client).await: Unit
    client
