package com.worxbend.obsctl.spikes.t05

import wvlet.uni.http.*
import wvlet.uni.test.*

import java.util.concurrent.{CompletableFuture, TimeUnit}
import scala.util.Try

/** Question (f): the ping setting and a dead peer. */
class HeartbeatTest extends UniTest:
  private val PingIntervalMillis = 500

  /** A server with the ping set, and a raw peer that does not answer pings. */
  private def withSilentPeer(
      body: (RawWebSocket, RecordingHandler) => Unit
  ): Unit =
    val serverSide = RecordingHandler()
    val config = Loopback
      .serving(path = "/", handler = serverSide)
      .withWebSocketPingIntervalMillis(PingIntervalMillis)
    config.start { server =>
      val raw = RawWebSocket.open(
        UpgradeRequest.to(port = server.localPort, path = "/")
      )
      body(raw, serverSide)
      raw.close()
    }

  test(
    "(f) the server closes a peer that never sent a frame with 1011 after two intervals"
  ) {
    if !Loopback.isSlowEnabled then skip("timing test; set OBSCTL_SLOW=1")
    withSilentPeer { (raw, serverSide) =>
      val opened = System.nanoTime()
      val closed = serverSide.awaitClose(Loopback.TimeoutMillis)
      val closedAfterMillis = Loopback.millisSince(opened)
      val first = raw.readFrame()
      val second = raw.readFrame()
      info(
        s"(f) server: ${closed} after ${closedAfterMillis} ms; peer read opcodes ${first.opcode} then ${second.opcode} (${second.closeCode} ${second.closeReason})"
      )
      closed shouldBe Closed(code = 1011, reason = "ping timeout")
      first.opcode shouldBe RawWebSocket.OpPing
      second.opcode shouldBe RawWebSocket.OpClose
      second.closeCode shouldBe 1011
      assert(closedAfterMillis >= 2 * PingIntervalMillis - 50)
      assert(closedAfterMillis < 3 * PingIntervalMillis)
    }
  }

  test(
    "(f) a peer that sends one frame and goes silent is closed about three intervals after that frame"
  ) {
    if !Loopback.isSlowEnabled then skip("timing test; set OBSCTL_SLOW=1")
    withSilentPeer { (raw, serverSide) =>
      Thread.sleep(PingIntervalMillis / 2L)
      raw.sendText("last words")
      val lastFrame = System.nanoTime()
      val closed = serverSide.awaitClose(Loopback.TimeoutMillis)
      val closedAfterMillis = Loopback.millisSince(lastFrame)
      val close = raw.readUntilClose()
      info(
        s"(f) server, peer sent one frame: ${closed} ${closedAfterMillis} ms after it"
      )
      closed shouldBe Closed(code = 1011, reason = "ping timeout")
      close.closeCode shouldBe 1011
      assert(closedAfterMillis >= 3 * PingIntervalMillis - 50)
      assert(closedAfterMillis < 4 * PingIntervalMillis)
    }
  }

  test(
    "(f) a peer that answers one ping and goes silent is pinged again after two intervals and closed after three"
  ) {
    if !Loopback.isSlowEnabled then skip("timing test; set OBSCTL_SLOW=1")
    withSilentPeer { (raw, serverSide) =>
      val firstPing = raw.readFrame()
      raw.sendFrame(
        opcode = RawWebSocket.OpPong,
        payload = firstPing.payload,
        isFinal = true
      )
      val answered = System.nanoTime()
      val secondPing = raw.readFrame()
      val secondPingAfterMillis = Loopback.millisSince(answered)
      val closed = serverSide.awaitClose(Loopback.TimeoutMillis)
      val closedAfterMillis = Loopback.millisSince(answered)
      val close = raw.readFrame()
      info(
        s"(f) server, peer answered one ping: next ping ${secondPingAfterMillis} ms, " +
          s"${closed} ${closedAfterMillis} ms after the pong"
      )
      (firstPing.opcode, secondPing.opcode) shouldBe (
        RawWebSocket.OpPing,
        RawWebSocket.OpPing
      )
      closed shouldBe Closed(code = 1011, reason = "ping timeout")
      close.closeCode shouldBe 1011
      assert(secondPingAfterMillis >= 2 * PingIntervalMillis - 50)
      assert(secondPingAfterMillis < 3 * PingIntervalMillis)
      assert(closedAfterMillis >= 3 * PingIntervalMillis - 50)
      assert(closedAfterMillis < 4 * PingIntervalMillis)
    }
  }

  test(
    "(f) a Uni client answers the server's pings, so an idle connection stays open"
  ) {
    if !Loopback.isSlowEnabled then skip("timing test; set OBSCTL_SLOW=1")
    val serverSide = RecordingHandler()
    val config = Loopback
      .serving(path = "/", handler = serverSide)
      .withWebSocketPingIntervalMillis(PingIntervalMillis)
    config.start { server =>
      val ctx = Loopback.connect(
        server = server,
        path = "/",
        handler = RecordingHandler()
      )
      Thread.sleep(6L * PingIntervalMillis)
      serverSide.isClosed shouldBe false
      ctx.close()
    }
  }

  test(
    "(f) the client pings and sends 1011 to a silent peer, but its handler never sees a close"
  ) {
    if !Loopback.isSlowEnabled then skip("timing test; set OBSCTL_SLOW=1")
    val silent = SilentServer.open(receiveBufferBytes = 65536)
    val handshake = CompletableFuture.runAsync(() => silent.serveOneHandshake())
    val client = RecordingHandler()
    val _ = Http.webSocketClient
      .connect(s"ws://127.0.0.1:${silent.port}/", client, PingIntervalMillis)
      .await
    handshake.get(Loopback.TimeoutMillis, TimeUnit.MILLISECONDS)
    val opened = System.nanoTime()
    val ping = silent.readFrame()
    val close = silent.readFrame()
    val closeSentAfterMillis = Loopback.millisSince(opened)
    val handlerClosed = Try(client.awaitClose(Loopback.TimeoutMillis))
    info(
      s"(f) client: ping, then close ${close.closeCode} '${close.closeReason}' after ${closeSentAfterMillis} ms; " +
        s"handler after 5 s more: ${handlerClosed}"
    )
    silent.close()
    ping.opcode shouldBe RawWebSocket.OpPing
    (close.opcode, close.closeCode, close.closeReason) shouldBe (
      RawWebSocket.OpClose,
      1011,
      "ping timeout"
    )
    assert(closeSentAfterMillis < 3 * PingIntervalMillis)
    handlerClosed.isFailure shouldBe true
  }
