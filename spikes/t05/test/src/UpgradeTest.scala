package com.worxbend.obsctl.spikes.t05

import wvlet.uni.http.*
import wvlet.uni.rx.Rx
import wvlet.uni.test.*

import java.util.concurrent.atomic.AtomicInteger

/** Questions (a), (b), (c) and (j): what happens before and at the upgrade. */
class UpgradeTest extends UniTest:
  private val RefuseHeader = "X-Refuse-With"
  private val CertHeader = "X-Obsctl-Client-Cert"
  private val Role = RequestAttribute[String]("role")

  /** Refuses with the status a test asks for; otherwise lets the upgrade go on.
    */
  private val refusingFilter = RxHttpFilter { (request, next) =>
    request.header(RefuseHeader) match
      case Some(code) =>
        Rx.single(Response(HttpStatus.ofCode(code.toInt)).withTextContent("no"))
      case None => next.handle(request)
  }

  private def echoServer(
      path: String,
      handlersCreated: AtomicInteger
  ): HttpServerConfig =
    Loopback.server.withWebSocketRoute(path, refusingFilter) { _ =>
      val _ = handlersCreated.incrementAndGet()
      RecordingHandler()
    }

  test("(a) a route filter answers 400, 403, 429 and 503 before the upgrade") {
    val handlersCreated = AtomicInteger(0)
    echoServer(path = "/", handlersCreated = handlersCreated).start { server =>
      for code <- Seq(400, 403, 429, 503) do
        val request = Request
          .get(Loopback.url(server = server, path = "/"))
          .setHeader(RefuseHeader, code.toString)
        val refused = intercept[HttpException] {
          Loopback.connect(request = request, handler = RecordingHandler())
        }
        refused.statusCode shouldBe Some(code)
        val raw = RawWebSocket.open(
          UpgradeRequest
            .to(port = server.localPort, path = "/")
            .withHeader(RefuseHeader, code.toString)
        )
        raw.status shouldBe code
        raw.close()
      handlersCreated.get() shouldBe 0
      RawWebSocket
        .open(UpgradeRequest.to(port = server.localPort, path = "/"))
        .status shouldBe 101
    }
  }

  test("(b) filter and handler both read the upgrade request's headers") {
    val filter = RxHttpFilter { (request, next) =>
      request.header(CertHeader) match
        case Some(cert) =>
          next.handle(request.withAttribute(Role, s"role-of-${cert}"))
        case None => Rx.single(Response(HttpStatus.Forbidden_403))
    }
    val config = Loopback.server.withWebSocketRoute("/", filter) { upgrade =>
      new WebSocketHandler:
        override def onOpen(ctx: WebSocketContext): Unit =
          val header = ctx.request.header(CertHeader).getOrElse("none")
          val role = ctx.request.attribute(Role).getOrElse("none")
          val factoryHeader = upgrade.header(CertHeader).getOrElse("none")
          ctx.send(s"header=${header} role=${role} factory=${factoryHeader}")
    }
    config.start { server =>
      val client = RecordingHandler()
      val request = Request
        .get(Loopback.url(server = server, path = "/"))
        .setHeader(CertHeader, "sha256:ab12")
      val ctx = Loopback.connect(request = request, handler = client)
      client.nextText() shouldBe "header=sha256:ab12 role=role-of-sha256:ab12 factory=sha256:ab12"
      ctx.close()
    }
  }

  test("(c) two servers with different routes run in one process") {
    val created = AtomicInteger(0)
    val plain = echoServer(path = "/client", handlersCreated = created)
    val tunnel = echoServer(path = "/agent", handlersCreated = created)
    plain.start { plainServer =>
      tunnel.start { tunnelServer =>
        val toPlain = RecordingHandler()
        val toTunnel = RecordingHandler()
        Loopback
          .connect(server = plainServer, path = "/client", handler = toPlain)
          .close()
        Loopback
          .connect(server = tunnelServer, path = "/agent", handler = toTunnel)
          .close()
        toPlain.awaitClose(Loopback.TimeoutMillis).code shouldBe 1000
        toTunnel.awaitClose(Loopback.TimeoutMillis).code shouldBe 1000
        created.get() shouldBe 2
        val wrongRoute = RawWebSocket.open(
          UpgradeRequest.to(port = plainServer.localPort, path = "/agent")
        )
        wrongRoute.status shouldBe 404
        wrongRoute.close()
      }
    }
  }

  private def statusForPublicHost(config: HttpServerConfig): Int =
    config.start { server =>
      val raw = RawWebSocket.open(
        UpgradeRequest
          .to(port = server.localPort, path = "/")
          .withHost("203.0.113.10:8455")
      )
      raw.close()
      raw.status
    }

  test("(j) a server bound to 0.0.0.0 accepts a public IP address as Host") {
    val created = AtomicInteger(0)
    val route = echoServer(path = "/", handlersCreated = created)
    statusForPublicHost(route.withHost("0.0.0.0")) shouldBe 101
  }

  test(
    "(j) a loopback-bound server refuses it with 403 unless the host check is off"
  ) {
    val created = AtomicInteger(0)
    val route = echoServer(path = "/", handlersCreated = created)
    statusForPublicHost(route) shouldBe 403
    statusForPublicHost(route.noHostCheck) shouldBe 101
  }
