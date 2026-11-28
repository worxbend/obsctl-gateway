package com.worxbend.obsctl.spikes.t05

import wvlet.uni.http.*
import wvlet.uni.test.*

import java.nio.charset.StandardCharsets

/** Questions (g) and (i): the message size limit and a 4 MiB message. */
class MessageSizeTest extends UniTest:
  private val LimitBytes = 1024
  private val FourMiB = 4 * 1024 * 1024
  private val OneMiB = 1024 * 1024

  private def limitedEcho(handler: EchoingHandler): HttpServerConfig =
    Loopback
      .serving(path = "/", handler = handler)
      .withWebSocketMaxFrameSize(LimitBytes)

  test("(g) a message at the limit passes; one byte over closes with 1009") {
    val serverSide = EchoingHandler()
    limitedEcho(serverSide).start { server =>
      val raw = RawWebSocket.open(
        UpgradeRequest.to(port = server.localPort, path = "/")
      )
      raw.sendText("a" * LimitBytes)
      raw.readFrame().payload.length shouldBe LimitBytes
      raw.sendText("a" * (LimitBytes + 1))
      val close = raw.readFrame()
      raw.close()
      (close.opcode, close.closeCode, close.closeReason) shouldBe
        (RawWebSocket.OpClose, 1009, "message too big")
      serverSide.awaitClose(Loopback.TimeoutMillis) shouldBe
        Closed(code = 1009, reason = "message too big")
    }
  }

  test("(g) the limit counts a fragmented message as a whole") {
    val serverSide = EchoingHandler()
    limitedEcho(serverSide).start { server =>
      val raw = RawWebSocket.open(
        UpgradeRequest.to(port = server.localPort, path = "/")
      )
      val half = ("a" * (LimitBytes / 2 + 1)).getBytes(StandardCharsets.UTF_8)
      raw.sendFrame(
        opcode = RawWebSocket.OpText,
        payload = half,
        isFinal = false
      )
      raw.sendFrame(
        opcode = RawWebSocket.OpContinuation,
        payload = half,
        isFinal = true
      )
      val close = raw.readFrame()
      raw.close()
      close.closeCode shouldBe 1009
    }
  }

  test("(g) a Uni client that sends too much sees close code 1009") {
    limitedEcho(EchoingHandler()).start { server =>
      val client = RecordingHandler()
      val ctx = Loopback.connect(server = server, path = "/", handler = client)
      ctx.send("a" * (LimitBytes + 1))
      client.awaitClose(Loopback.TimeoutMillis) shouldBe
        Closed(code = 1009, reason = "message too big")
    }
  }

  test("(g) the server's default limit is 1 MiB") {
    val serverSide = EchoingHandler()
    Loopback.serving(path = "/", handler = serverSide).start { server =>
      val client = RecordingHandler()
      val ctx = Loopback.connect(server = server, path = "/", handler = client)
      ctx.send("a" * OneMiB)
      client.nextText().length shouldBe OneMiB
      ctx.send("a" * (OneMiB + 1))
      client.awaitClose(Loopback.TimeoutMillis).code shouldBe 1009
    }
  }

  test("(i) a 4 MiB text message passes Uni's client and server both ways") {
    val serverSide = EchoingHandler()
    val config = Loopback
      .serving(path = "/", handler = serverSide)
      .withWebSocketMaxFrameSize(FourMiB)
    config.start { server =>
      val client = RecordingHandler()
      val ctx = Loopback.connect(server = server, path = "/", handler = client)
      val message = "0123456789abcdef" * (FourMiB / 16)
      message.getBytes(StandardCharsets.UTF_8).length shouldBe 4194304
      ctx.send(message)
      client.nextText() shouldBe message
      ctx.close()
    }
  }

  test("(i) Uni's client accepts a message larger than any server limit") {
    val config = Loopback.server.withWebSocketRoute("/") { _ =>
      new WebSocketHandler:
        override def onOpen(ctx: WebSocketContext): Unit =
          ctx.send("b" * (2 * FourMiB))
    }
    config.start { server =>
      val client = RecordingHandler()
      val ctx = Loopback.connect(server = server, path = "/", handler = client)
      client.nextText().length shouldBe 2 * FourMiB
      ctx.close()
    }
  }
