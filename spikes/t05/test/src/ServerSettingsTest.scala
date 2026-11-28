package com.worxbend.obsctl.spikes.t05

import wvlet.uni.http.*
import wvlet.uni.rx.Rx
import wvlet.uni.test.*

import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicReference

/** Question (k): which server settings can change only at start. */
class ServerSettingsTest extends UniTest:

  test("(k) a running server offers no way to change its configuration") {
    // Static methods are Scala's forwarders for trait defaults (`close$`), not part of the API.
    val serverMethods = classOf[HttpServer].getMethods
      .filterNot(method => Modifier.isStatic(method.getModifiers))
      .map(_.getName)
      .toSet
    serverMethods shouldBe
      Set(
        "whenReady",
        "localAddress",
        "localPort",
        "isRunning",
        "stop",
        "awaitTermination",
        "close"
      )
  }

  test("(k) what a filter reads at each upgrade changes without a restart") {
    val refusal = AtomicReference[Option[HttpStatus]](None)
    val filter = RxHttpFilter { (request, next) =>
      refusal
        .get()
        .fold(next.handle(request))(status => Rx.single(Response(status)))
    }
    val config =
      Loopback.server.withWebSocketRoute("/", filter)(_ => RecordingHandler())
    config.start { server =>
      def status(): Int =
        val raw = RawWebSocket.open(
          UpgradeRequest.to(port = server.localPort, path = "/")
        )
        raw.close()
        raw.status
      status() shouldBe 101
      refusal.set(Some(HttpStatus.ServiceUnavailable_503))
      status() shouldBe 503
      refusal.set(None)
      status() shouldBe 101
    }
  }

  test(
    "(k) maxStreamingConnections, fixed at start, answers 503 past the cap"
  ) {
    val config = Loopback.server
      .withMaxStreamingConnections(1)
      .withWebSocketRoute("/")(_ => RecordingHandler())
    config.start { server =>
      val request = UpgradeRequest.to(port = server.localPort, path = "/")
      val first = RawWebSocket.open(request)
      val second = RawWebSocket.open(request)
      info(s"(k) statuses with a cap of 1: ${first.status}, ${second.status}")
      first.close()
      second.close()
      (first.status, second.status) shouldBe (101, 503)
    }
  }
