package com.worxbend.obsctl.spikes.t05

import wvlet.uni.http.*
import wvlet.uni.test.*

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.{CompletableFuture, TimeUnit}
import scala.util.Try

/** Questions (d) and (e): `send` from other threads, and a peer that stops
  * reading.
  */
class SendTest extends UniTest:
  private val MessagesPerThread = 2500
  private val Threads = 4
  private val ChunkBytes = 64 * 1024
  private val SmallReceiveBufferBytes = 4096

  /** Uni's `writeTimeoutMillis` when it is not set. */
  private val DefaultWriteTimeoutMillis = 30_000

  /** Sends "<thread>:<index>" from `Threads` threads at once, none of them
    * Uni's.
    */
  private def sendFromThreads(ctx: WebSocketContext): Unit =
    val senders = (0 until Threads).map { thread =>
      Thread.ofPlatform().start { () =>
        (0 until MessagesPerThread).foreach(i => ctx.send(s"${thread}:${i}"))
      }
    }
    senders.foreach(_.join())

  /** Each thread's messages arrive whole and in the order that thread sent
    * them.
    */
  private def assertPerThreadOrder(received: Seq[String]): Unit =
    received.size shouldBe Threads * MessagesPerThread
    val byThread = received.map(_.split(':')).groupMap(_(0).toInt)(_(1).toInt)
    byThread.keySet shouldBe (0 until Threads).toSet
    byThread.values.foreach(_ shouldBe (0 until MessagesPerThread))

  test("(d) server send from other threads keeps each thread's frame order") {
    val opened = CompletableFuture[WebSocketContext]()
    val config = Loopback.server.withWebSocketRoute("/") { _ =>
      new WebSocketHandler:
        override def onOpen(ctx: WebSocketContext): Unit =
          val _ = opened.complete(ctx)
    }
    config.start { server =>
      val client = RecordingHandler()
      val clientCtx =
        Loopback.connect(server = server, path = "/", handler = client)
      sendFromThreads(opened.get(Loopback.TimeoutMillis, TimeUnit.MILLISECONDS))
      assertPerThreadOrder(
        Seq.fill(Threads * MessagesPerThread)(client.nextText())
      )
      clientCtx.close()
    }
  }

  test("(d) client send from other threads keeps each thread's frame order") {
    val serverSide = RecordingHandler()
    Loopback.serving(path = "/", handler = serverSide).start { server =>
      val clientCtx = Loopback.connect(
        server = server,
        path = "/",
        handler = RecordingHandler()
      )
      sendFromThreads(clientCtx)
      assertPerThreadOrder(
        Seq.fill(Threads * MessagesPerThread)(serverSide.nextText())
      )
      clientCtx.close()
    }
  }

  /** How long a send must be in progress before the test treats it as blocked.
    */
  private val BlockedMillis = 300L

  /** Observations of one server-side stall; times in milliseconds. */
  private final case class Stall(
      bytesBeforeBlock: Long,
      closedAfterMillis: Long,
      closed: Closed,
      closeCallMillis: Option[Long],
      peerSaw: String
  )

  /** Waits until one send has been in progress for `BlockedMillis` and returns
    * when that send started. `sendStartedAt` is 0 while no send is in progress.
    */
  private def awaitBlockedSend(sendStartedAt: AtomicLong): Long =
    val deadline = System.nanoTime() + Loopback.TimeoutMillis * 1_000_000L
    var blockedAt = 0L
    while blockedAt == 0L do
      if System.nanoTime() > deadline then
        throw AssertionError("no send blocked within the timeout")
      val started = sendStartedAt.get()
      if started != 0L && Loopback.millisSince(started) >= BlockedMillis then
        blockedAt = started
      else Thread.sleep(5)
    blockedAt

  /** A sender thread writes 64 KiB messages to a raw client that never reads,
    * until the server gives up. With `closeWhileBlocked` the test thread calls
    * `close(1013, ...)` while a send is blocked.
    */
  private def stallServerSend(
      writeTimeoutMillis: Option[Int],
      closeWhileBlocked: Boolean
  ): Stall =
    val serverSide = RecordingHandler()
    val base = Loopback.serving(path = "/", handler = serverSide)
    val config = writeTimeoutMillis.fold(base)(base.withWriteTimeoutMillis)
    config.start { server =>
      val raw = RawWebSocket.openWithReceiveBuffer(
        request = UpgradeRequest.to(port = server.localPort, path = "/"),
        receiveBufferBytes = SmallReceiveBufferBytes
      )
      val ctx = serverSide.awaitOpen()
      val chunk = "x" * ChunkBytes
      val sendStartedAt = AtomicLong(0L)
      val bytesSent = AtomicLong(0L)
      val sender = Thread.ofPlatform().start { () =>
        while !serverSide.isClosed do
          sendStartedAt.set(System.nanoTime())
          ctx.send(chunk)
          sendStartedAt.set(0L)
          val _ = bytesSent.addAndGet(ChunkBytes)
      }
      val blockedAt = awaitBlockedSend(sendStartedAt)
      val bytesBeforeBlock = bytesSent.get()
      val closeCallMillis = Option.when(closeWhileBlocked) {
        val started = System.nanoTime()
        ctx.close(1013, "buffer limit")
        Loopback.millisSince(started)
      }
      val writeTimeout = writeTimeoutMillis.getOrElse(DefaultWriteTimeoutMillis)
      val closed = serverSide.awaitClose(writeTimeout + Loopback.TimeoutMillis)
      val closedAfterMillis = Loopback.millisSince(blockedAt)
      sender.join(Loopback.TimeoutMillis)
      val peerSaw = Try(raw.readUntilClose()).fold(
        e => e.toString,
        frame => s"close ${frame.closeCode}"
      )
      raw.close()
      Stall(
        bytesBeforeBlock = bytesBeforeBlock,
        closedAfterMillis = closedAfterMillis,
        closed = closed,
        closeCallMillis = closeCallMillis,
        peerSaw = peerSaw
      )
    }

  test(
    "(e) server send blocks on a peer that stops reading; the write timeout ends it with 1013"
  ) {
    if !Loopback.isSlowEnabled then skip("timing test; set OBSCTL_SLOW=1")
    val stall =
      stallServerSend(
        writeTimeoutMillis = Some(1000),
        closeWhileBlocked = false
      )
    info(s"(e) server, writeTimeoutMillis=1000: ${stall}")
    stall.closed shouldBe Closed(code = 1013, reason = "write stalled")
    assert(stall.closedAfterMillis >= 1000 && stall.closedAfterMillis < 2500)
    // The socket is full, so no close frame reaches the peer: it reads to the end of the stream.
    stall.peerSaw shouldContain "EOFException"
  }

  test(
    "(e) close called while a send is blocked waits for the write timeout; onClose reports the caller's code"
  ) {
    if !Loopback.isSlowEnabled then skip("timing test; set OBSCTL_SLOW=1")
    val stall =
      stallServerSend(writeTimeoutMillis = Some(2000), closeWhileBlocked = true)
    info(s"(e) server, close while blocked, writeTimeoutMillis=2000: ${stall}")
    // close takes the send's write lock, so it returns only when the write timeout aborts the socket.
    stall.closed shouldBe Closed(code = 1013, reason = "buffer limit")
    val closeCallMillis = stall.closeCallMillis.getOrElse(-1L)
    assert(closeCallMillis >= 2000 - BlockedMillis - 100)
    assert(stall.closedAfterMillis >= 2000 && stall.closedAfterMillis < 3500)
    stall.peerSaw shouldContain "EOFException"
  }

  test(
    "(e) with the default write timeout the stalled connection ends after about 30 s"
  ) {
    if !Loopback.isSlowEnabled then skip("timing test; set OBSCTL_SLOW=1")
    val stall =
      stallServerSend(writeTimeoutMillis = None, closeWhileBlocked = false)
    info(s"(e) server, default write timeout: ${stall}")
    stall.closed shouldBe Closed(code = 1013, reason = "write stalled")
    assert(
      stall.closedAfterMillis >= 30_000 && stall.closedAfterMillis < 32_000
    )
  }

  test("(e) client send never blocks; past 16 MiB queued it aborts with 1013") {
    if !Loopback.isSlowEnabled then skip("timing test; set OBSCTL_SLOW=1")
    val silent = SilentServer.open(receiveBufferBytes = SmallReceiveBufferBytes)
    val handshake = CompletableFuture.runAsync(() => silent.serveOneHandshake())
    val client = RecordingHandler()
    val ctx = Loopback.connect(
      request = Request.get(s"ws://127.0.0.1:${silent.port}/"),
      handler = client
    )
    handshake.get(Loopback.TimeoutMillis, TimeUnit.MILLISECONDS)
    val chunk = "x" * ChunkBytes
    val started = System.nanoTime()
    var bytesSent = 0L
    while !client.isClosed && bytesSent < 64L * 1024 * 1024 do
      ctx.send(chunk)
      bytesSent += ChunkBytes
    val elapsedMillis = (System.nanoTime() - started) / 1_000_000L
    val closed = client.awaitClose(Loopback.TimeoutMillis)
    val peerSaw = Try(silent.readUntilClose())
    info(
      s"(e) client: ${bytesSent} bytes in ${elapsedMillis} ms, then ${closed}; peer read ${peerSaw}"
    )
    silent.close()
    closed shouldBe Closed(code = 1013, reason = "send buffer full")
    // The client aborts the socket: the peer reads the data that got through, then no close frame.
    peerSaw.toString shouldContain "EOFException"
    assert(bytesSent > 16L * 1024 * 1024 && bytesSent < 24L * 1024 * 1024)
    assert(elapsedMillis < 2000)
  }
