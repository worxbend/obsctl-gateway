package com.worxbend.obsctl.agent

import com.worxbend.obsctl.protocol.tunnel.TunnelProtocol
import java.util.concurrent.{CompletableFuture, CountDownLatch, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.AtomicReference
import wvlet.uni.http.{Request, WebSocketContext, WebSocketHandler}

/** One data channel the agent opened on the scripted relay: it records the frames the agent sends and sends only what
  * a test tells it to. It exists from the upgrade request on, before the agent's `dial` can return.
  */
final class ScriptedDataChannel private[agent] (upgrade: Request) extends WebSocketHandler:
  private val opened = CompletableFuture[WebSocketContext]()
  private val texts  = LinkedBlockingQueue[String]()
  private val closed = CompletableFuture[Closed]()
  private val held   = AtomicReference[Option[CountDownLatch]](None)

  /** Stops the read loop after the next frame, so the agent's send queue can fill. */
  def holdIncoming(): Unit = held.set(Some(CountDownLatch(1)))

  def releaseIncoming(): Unit = held.get().foreach(_.countDown())

  /** The session header the agent's upgrade carried. */
  def sessionHeader: Option[String] = upgrade.header(TunnelProtocol.Headers.Session)

  /** The certificate header the edge would have set. */
  def certificateHeader: Option[String] = upgrade.header(TunnelProtocol.Headers.ClientCert)

  def nextFrame(): String =
    Option(texts.poll(ScriptedRelay.TimeoutMillis, TimeUnit.MILLISECONDS))
      .getOrElse(throw AssertionError("no frame from the agent on the data channel"))

  def send(text: String): Unit = socket.send(text)

  def sendBinary(bytes: Array[Byte]): Unit = socket.send(bytes)

  def close(code: Int, reason: String): Unit = socket.close(code, reason)

  def awaitClose(): Closed = closed.get(ScriptedRelay.TimeoutMillis, TimeUnit.MILLISECONDS)

  override def onOpen(ctx: WebSocketContext): Unit = opened.complete(ctx): Unit

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
    texts.put(message)
    held.get().foreach(_.await())

  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
    closed.complete(Closed(code = statusCode, reason = reason)): Unit

  private def socket: WebSocketContext = opened.get(ScriptedRelay.TimeoutMillis, TimeUnit.MILLISECONDS)
