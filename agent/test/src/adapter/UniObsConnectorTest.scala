package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.domain.{ObsFrameSink, ObsPipe, ObsSessionRequest}
import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, Hello, Identified, Identify}
import com.worxbend.obsctl.protocol.tunnel.{ObsStatus, SessionFailure}
import com.worxbend.obsctl.testkit.{FakeObsServer, FakeObsSettings}
import java.net.{ServerSocket, Socket}
import java.util.concurrent.{CompletableFuture, LinkedBlockingQueue, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.util.Using
import wvlet.uni.http.{Http, WebSocketContext, WebSocketHandler}
import wvlet.uni.test.*

class UniObsConnectorTest extends UniTest:
  private val password      = Sensitive("local-obs-password")
  private val protectedFake = FakeObsSettings.withPassword(password = password)
  private val obsctlRequest = ObsSessionRequest(rpcVersion = 1, eventSubscriptions = Some(65615L))
  // Room for a first handshake in a cold JVM while the other suites run; no test waits this one out.
  private val timeout                = 5.seconds
  private val shortTimeout           = 300.millis
  private val waitMillis             = 5000L
  private val slackMillis            = 500L
  private val dropCloseTimeoutMillis = 15000L

  /** Timing assertions run only when asked for (SPEC 10). */
  private val slowTestsEnabled = sys.env.get("OBSCTL_SLOW").contains("1")

  private def withFake[A](settings: FakeObsSettings)(body: FakeObsServer => A): A =
    Using.resource(FakeObsServer.start(settings = settings))(body)

  private def connector(url: String, secret: Sensitive[String], timeout: FiniteDuration): UniObsConnector =
    UniObsConnector(url = url, password = secret, timeout = timeout)

  private def opened(fake: FakeObsServer, request: ObsSessionRequest, sink: RecordingSink): ObsPipe =
    connector(url = fake.url, secret = password, timeout = timeout)
      .open(request = request, sink = sink)
      .fold(failure => fail(s"open failed: ${failure}"), identity)

  /** A port nothing listens on. */
  private def closedPort(): Int = Using.resource(ServerSocket(0))(_.getLocalPort)

  /** Accepts TCP connections but never answers the WebSocket upgrade, like a host that hangs. */
  private def withSilentServer[A](body: Int => A): A =
    Using.resource(ServerSocket(0)): listener =>
      val accepted = CompletableFuture.supplyAsync(() => listener.accept())
      try body(listener.getLocalPort)
      finally accepted.thenAccept((socket: Socket) => socket.close()): Unit

  /** Accepts the WebSocket upgrade but never sends Hello; completes `closed` with the close code it receives. */
  private def withMuteObs[A](closed: CompletableFuture[Int])(body: Int => A): A =
    withScriptedObs(handler = new WebSocketHandler:
      override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
        closed.complete(statusCode): Unit)(body)

  /** Accepts the WebSocket upgrade, then goes away before Hello, as OBS does when it shuts down. */
  private def withLeavingObs[A](body: Int => A): A =
    withScriptedObs(handler = new WebSocketHandler:
      override def onOpen(ctx: WebSocketContext): Unit = ctx.close(1001, "going away"))(body)

  /** Identifies a client without a password, then sends a binary frame; completes `closed` with the close code. */
  private def withBinaryObs[A](closed: CompletableFuture[Int])(body: Int => A): A =
    withScriptedObs(handler = new WebSocketHandler:
      override def onOpen(ctx: WebSocketContext): Unit =
        ctx.send(
          HandshakeCodec.encodeHello(
            Hello(obsStudioVersion = "31.1.2", obsWebSocketVersion = "5.6.3", rpcVersion = 1, authentication = None)
          )
        )

      override def onTextMessage(ctx: WebSocketContext, message: String): Unit =
        ctx.send(HandshakeCodec.encodeIdentified(Identified(negotiatedRpcVersion = 1)))
        ctx.send(Array[Byte](1, 2, 3))

      override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
        closed.complete(statusCode): Unit)(body)

  private def withScriptedObs[A](handler: WebSocketHandler)(body: Int => A): A =
    val server = Http.server
      .withName("scripted-obs")
      .withHost("127.0.0.1")
      .withPort(0)
      .withShutdownTimeoutMillis(0)
      .withWebSocketRoute("/")(_ => handler)
      .start()
    try body(server.localPort)
    finally server.stop()

  /** Opens against a host that hangs after TCP accept; returns the result and how long `open` took. */
  private def openAgainstSilentServer(): (Either[SessionFailure, ObsPipe], Long) =
    withSilentServer { port =>
      val startedAt = System.nanoTime()
      val result    = connector(url = s"ws://127.0.0.1:${port}", secret = password, timeout = shortTimeout)
        .open(request = obsctlRequest, sink = RecordingSink())
      (result, (System.nanoTime() - startedAt) / 1_000_000L)
    }

  private def eventually(condition: => Boolean): Boolean =
    val deadline = System.nanoTime() + waitMillis * 1_000_000L
    while !condition && System.nanoTime() < deadline do Thread.sleep(10)
    condition

  test("against FakeObsServer, open returns the negotiated rpcVersion") {
    withFake(settings = protectedFake) { fake =>
      opened(fake = fake, request = obsctlRequest, sink = RecordingSink()).negotiatedRpcVersion shouldBe 1
      eventually(fake.identifiedConnections == 1) shouldBe true
    }
  }

  test("against an OBS without a password, open identifies without authentication") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      opened(fake = fake, request = obsctlRequest, sink = RecordingSink()).negotiatedRpcVersion shouldBe 1
      fake.received.headOption.map(frame => HandshakeCodec.decodeIdentify(frame.text).map(_.authentication)) shouldBe
        Some(Right(None))
    }
  }

  test("a wrong local password yields ObsAuthFailed") {
    withFake(settings = protectedFake) { fake =>
      connector(url = fake.url, secret = Sensitive("wrong-password"), timeout = timeout)
        .open(request = obsctlRequest, sink = RecordingSink()) shouldBe Left(SessionFailure.ObsAuthFailed)
    }
  }

  test("an rpcVersion OBS does not support yields ObsRejected") {
    withFake(settings = protectedFake) { fake =>
      connector(url = fake.url, secret = password, timeout = timeout)
        .open(request = obsctlRequest.copy(rpcVersion = 2), sink = RecordingSink()) shouldBe
        Left(SessionFailure.ObsRejected)
    }
  }

  test("an OBS that refuses the connection yields ObsUnreachable") {
    connector(url = s"ws://127.0.0.1:${closedPort()}", secret = password, timeout = timeout)
      .open(request = obsctlRequest, sink = RecordingSink()) shouldBe Left(SessionFailure.ObsUnreachable)
  }

  test("an OBS that never answers the upgrade yields ObsUnreachable without hanging") {
    val (result, elapsedMillis) = openAgainstSilentServer()
    result shouldBe Left(SessionFailure.ObsUnreachable)
    // A bound far above the timeout: it shows the call does not hang, without asserting precise timing.
    (elapsedMillis < waitMillis) shouldBe true
  }

  test("an OBS that never answers the upgrade yields ObsUnreachable within the timeout") {
    if !slowTestsEnabled then skip("asserts timing; set OBSCTL_SLOW=1")
    val (result, elapsedMillis) = openAgainstSilentServer()
    result shouldBe Left(SessionFailure.ObsUnreachable)
    (elapsedMillis < shortTimeout.toMillis + slackMillis) shouldBe true
  }

  test("an OBS that opens the WebSocket but never sends Hello yields Timeout and is closed") {
    val closed = CompletableFuture[Int]()
    withMuteObs(closed = closed) { port =>
      connector(url = s"ws://127.0.0.1:${port}", secret = password, timeout = shortTimeout)
        .open(request = obsctlRequest, sink = RecordingSink()) shouldBe Left(SessionFailure.Timeout)
      closed.get(waitMillis, TimeUnit.MILLISECONDS) shouldBe 1000
    }
  }

  test("an OBS that goes away with 1001 during the handshake yields ObsUnreachable") {
    withLeavingObs { port =>
      connector(url = s"ws://127.0.0.1:${port}", secret = password, timeout = timeout)
        .open(request = obsctlRequest, sink = RecordingSink()) shouldBe Left(SessionFailure.ObsUnreachable)
    }
  }

  test("frames written to the pipe arrive at OBS unchanged") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val pipe  = opened(fake = fake, request = obsctlRequest, sink = RecordingSink())
      val frame = """{ "op":6,"d":{"requestType":"GetVersion",  "requestId":"übung-1","extra":1.50} }"""
      pipe.send(frame = frame)
      eventually(fake.received.size == 2) shouldBe true
      fake.received.map(_.text).last shouldBe frame
    }
  }

  test("frames from OBS after Identified reach the sink, and Hello and Identified do not") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val sink     = RecordingSink()
      val pipe     = opened(fake = fake, request = obsctlRequest, sink = sink)
      pipe.send(frame = """{"op":6,"d":{"requestType":"GetVersion","requestId":"r-7"}}""")
      val response = sink.nextFrame()
      response shouldContain "\"op\":7"
      response shouldContain "\"requestId\":\"r-7\""
      sink.isEmpty shouldBe true
    }
  }

  test("an Identify without eventSubscriptions stays without it") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      opened(fake = fake, request = obsctlRequest.copy(eventSubscriptions = None), sink = RecordingSink()): Unit
      val identify = fake.received.map(_.text).headOption.getOrElse(fail("OBS received no Identify"))
      identify shouldNotContain "eventSubscriptions"
      HandshakeCodec.decodeIdentify(identify) shouldBe
        Right(Identify(rpcVersion = 1, authentication = None, eventSubscriptions = None))
    }
  }

  test("an Identify with eventSubscriptions carries the client's mask") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      opened(fake = fake, request = obsctlRequest, sink = RecordingSink()): Unit
      fake.received.headOption.map(frame =>
        HandshakeCodec.decodeIdentify(frame.text).map(_.eventSubscriptions)
      ) shouldBe
        Some(Right(Some(65615L)))
    }
  }

  test("an OBS close code reaches the sink unchanged") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val sink = RecordingSink()
      opened(fake = fake, request = obsctlRequest, sink = sink): Unit
      fake.closeConnections(code = 4011, reason = "forced")
      sink.awaitClosed().code shouldBe 4011
    }
  }

  test("a binary frame from OBS closes the OBS connection with 1008, a code the JDK client can send") {
    val closed = CompletableFuture[Int]()
    withBinaryObs(closed = closed) { port =>
      val sink = RecordingSink()
      connector(url = s"ws://127.0.0.1:${port}", secret = password, timeout = timeout)
        .open(request = obsctlRequest, sink = sink)
        .isRight shouldBe true
      sink.awaitClosed().code shouldBe 1008
      closed.get(waitMillis, TimeUnit.MILLISECONDS) shouldBe 1008
    }
  }

  test("an OBS that drops the connection is reported to the sink as 1006") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val sink = RecordingSink()
      opened(fake = fake, request = obsctlRequest, sink = sink): Unit
      fake.kill()
      // A dropped socket can outlast the sink's usual wait. This close alone waits longer.
      sink.awaitClosed(timeoutMillis = dropCloseTimeoutMillis).code shouldBe 1006
    }
  }

  test("closing the pipe reports our code to the sink once and ends the OBS connection") {
    withFake(settings = FakeObsSettings.noPassword) { fake =>
      val sink = RecordingSink()
      val pipe = opened(fake = fake, request = obsctlRequest, sink = sink)
      pipe.close(code = 1000, reason = "client left")
      sink.awaitClosed() shouldBe SinkClosed(code = 1000, reason = "client left")
      eventually(fake.openConnections == 0) shouldBe true
      sink.closeCount shouldBe 1
    }
  }

  test("the probe returns OBS's versions and leaves") {
    withFake(settings = protectedFake) { fake =>
      connector(url = fake.url, secret = password, timeout = timeout).probe() shouldBe ObsStatus(
        reachable           = true,
        obsStudioVersion    = Some("31.1.2"),
        obsWebSocketVersion = Some("5.6.3"),
        rpcVersion          = Some(1),
      )
      eventually(fake.openConnections == 0) shouldBe true
      fake.received shouldBe Vector.empty
    }
  }

  test("the probe reports an empty obsStudioVersion as absent") {
    withFake(settings = FakeObsSettings.noPassword.copy(obsStudioVersion = Hello.UnknownObsStudioVersion)) { fake =>
      connector(url = fake.url, secret = password, timeout = timeout).probe().obsStudioVersion shouldBe None
    }
  }

  test("the probe of an OBS that cannot be reached says unreachable") {
    connector(url = s"ws://127.0.0.1:${closedPort()}", secret = password, timeout = timeout).probe() shouldBe
      ObsStatus(reachable = false, obsStudioVersion = None, obsWebSocketVersion = None, rpcVersion = None)
  }

final case class SinkClosed(code: Int, reason: String)

/** Records what a pipe delivers, so a test can wait on it. */
final class RecordingSink extends ObsFrameSink:
  private val frames     = LinkedBlockingQueue[String]()
  private val firstClose = CompletableFuture[SinkClosed]()
  private val closes     = AtomicInteger(0)

  def received(frame: String): Unit = frames.put(frame)

  def closed(code: Int, reason: String): Unit =
    closes.incrementAndGet(): Unit
    firstClose.complete(SinkClosed(code = code, reason = reason)): Unit

  def nextFrame(): String =
    Option(frames.poll(RecordingSink.TimeoutMillis, TimeUnit.MILLISECONDS))
      .getOrElse(throw AssertionError("no frame within the timeout"))

  def isEmpty: Boolean = frames.isEmpty

  def awaitClosed(timeoutMillis: Long): SinkClosed = firstClose.get(timeoutMillis, TimeUnit.MILLISECONDS)

  def awaitClosed(): SinkClosed = awaitClosed(timeoutMillis = RecordingSink.TimeoutMillis)

  def closeCount: Int = closes.get()

object RecordingSink:
  val TimeoutMillis = 5000L
