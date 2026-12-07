package com.worxbend.obsctl.e2e

import com.worxbend.obs.websocket.client.{
  BatchResult,
  EventSubscriptions,
  Next,
  ObsConfig,
  ObsError,
  ObsSession,
  PasswordProvider,
}
import com.worxbend.obs.websocket.client.protocol.Event
import com.worxbend.obs.websocket.client.protocol.requests.GetVersion
import com.worxbend.obs.websocket.client.transport.sttp.SttpObsClient
import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, ObsAuthentication}
import com.worxbend.obsctl.testkit.FakeObsServer
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets
import java.util.concurrent.{CompletableFuture, CountDownLatch, LinkedBlockingQueue, TimeUnit}
import scala.util.Try
import wvlet.uni.http.{Http, WebSocketContext, WebSocketHandler}
import scala.annotation.tailrec
import wvlet.uni.test.*

/** A real client library, `obs-websocket-client-sttp`, through the plain door, relay and agent to the fake OBS, all
  * in this JVM (SPEC 10, End-to-end; S1, S8).
  */
class EndToEndTest extends UniTest:
  private val GatewayPassword = "e2e-gateway-password-1f3a"
  private val ObsPassword     = "e2e-obs-password-9c4d"
  private val Environment     = Map(LocalStack.ObsPasswordVariable -> ObsPassword)

  private val ScenesIntent      = 4L       // EventSubscription::Scenes, part of the client's default mask
  private val InputActiveIntent = 1L << 17 // EventSubscription::InputActiveStateChanged, high volume, opt-in only
  private val TimeoutMillis     = 10000L
  private val StatusBoundMillis = 2000L

  private def withStack[A](body: RunningStack => A): A =
    LocalStack
      .run(
        options         = StackOptions(obs = ObsTarget.Fake, host = LocalStack.DefaultHost, plainPort = 0),
        gatewayPassword = Sensitive(GatewayPassword),
        environment     = Environment,
      )(body)
      .fold(problem => fail(problem), identity)

  private def fakeOf(stack: RunningStack): FakeObsServer = stack.fakeObs.getOrElse(fail("the stack started no fake"))

  private def versionOf(url: String): Either[ObsError, String] =
    connectUrl(url = url, password = GatewayPassword) { session =>
      session.request(request = GetVersion()).map(_.obsVersion)
    }.flatten

  private def connectUrl[A](url: String, password: String)(use: ObsSession => A): Either[ObsError, A] =
    SttpObsClient.connect(config =
      ObsConfig(uri = url, passwordProvider = PasswordProvider.fixed(value = Some(password)))
    )(use = use)

  private def connect[A](stack: RunningStack, password: String)(use: ObsSession => A): Either[ObsError, A] =
    connectUrl(url = stack.clientUrl, password = password)(use = use)

  private def withinBound(startNanos: Long): Unit =
    val elapsed = (System.nanoTime() - startNanos) / 1_000_000L
    if elapsed >= StatusBoundMillis then fail(s"the status change took $elapsed ms")

  private def upgradeStatus(url: String): Int =
    val uri    = java.net.URI.create(url)
    val socket = new Socket()
    try
      socket.connect(new InetSocketAddress(uri.getHost, uri.getPort), StatusBoundMillis.toInt)
      socket.setSoTimeout(StatusBoundMillis.toInt)
      val request =
        s"GET / HTTP/1.1\r\nHost: ${uri.getHost}:${uri.getPort}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
          "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n"
      socket.getOutputStream.write(request.getBytes(StandardCharsets.UTF_8))
      socket.getOutputStream.flush()
      val line = readLine(in = socket.getInputStream)
      line.split(" ", 3) match
        case Array(_, code, _*) => code.toIntOption.getOrElse(fail(s"no status in '$line'"))
        case _                  => fail(s"no status in '$line'")
    finally socket.close()

  private def readLine(in: java.io.InputStream): String =
    val builder = new StringBuilder
    var next    = in.read()
    while next >= 0 && next != '\n' do
      if next != '\r' then builder.append(next.toChar)
      next = in.read()
    builder.toString

  private def rebindObs(fake: FakeObsServer): FakeObsServer =
    val settings = fake.settings.copy(port = fake.port)
    rebind(left = 50, open = () => FakeObsServer.start(settings = settings))

  private def rebind[A](left: Int, open: () => A): A =
    Try(open()) match
      case scala.util.Success(value)         => value
      case scala.util.Failure(_) if left > 0 =>
        Thread.sleep(20)
        rebind(left = left - 1, open = open)
      case scala.util.Failure(error) => throw error

  /** Repeats `attempt` until it holds; for what the fake applies on its own thread. */
  @tailrec
  private def eventually(deadline: Long)(attempt: => Boolean): Boolean =
    if attempt then true
    else if System.currentTimeMillis() > deadline then false
    else
      Thread.sleep(10)
      eventually(deadline = deadline)(attempt)

  private def deadline: Long = System.currentTimeMillis() + TimeoutMillis

  private def nextEventType(next: Next[Event]): String = next match
    case Next.Item(event) => event.eventType
    case other            => fail(s"expected an event, got $other")

  private def connectionsAskingVersion(fake: FakeObsServer): Int =
    fake.received.filter(_.text.contains("GetVersion")).map(_.connection).distinct.size

  /** S1 as one client session: GetVersion, a RequestBatch, an event, Reidentify, and an event only Reidentify unlocks.
    */
  private def fullSession(stack: RunningStack): Either[ObsError, Seq[String]] =
    val fake = fakeOf(stack)
    connect(stack = stack, password = GatewayPassword) { session =>
      for
        version   <- session.request(request = GetVersion())
        batch     <- session.batch(requests = Vector(GetVersion(), GetVersion()))
        widened   <- EventSubscriptions.fromLong(value = EventSubscriptions.normal.value | InputActiveIntent)
        eventSeen <- session.withRawEvents() { subscription =>
                       fake.emit(
                         eventType   = "CurrentProgramSceneChanged",
                         eventIntent = ScenesIntent,
                         eventData   =
                           """{"sceneName":"Szene ü","sceneUuid":"6f1c"}""",
                       ) shouldBe 1
                       val beforeReidentify = nextEventType(next = subscription.next())
                       session.reidentify(subscriptions = widened).fold(error => fail(error.toString), identity)
                       // The fake delivers only once it has applied the Reidentify that came through the stack.
                       eventually(deadline = deadline)(
                         fake.emit(
                           eventType   = "InputActiveStateChanged",
                           eventIntent = InputActiveIntent,
                           eventData   =
                             """{"inputName":"Cam","inputUuid":"9e2b","videoActive":true}""",
                         ) == 1
                       ) shouldBe true
                       Seq(beforeReidentify, nextEventType(next = subscription.next()))
                     }
      yield
        version.obsVersion shouldBe "31.1.2"
        batch shouldMatch
          { case Vector(BatchResult.Completed("GetVersion", Right(_)), BatchResult.Completed(_, Right(_))) => }
        eventSeen
    }.flatten

  test("S1: a real client connects through relay and agent, runs requests, a batch, Reidentify and receives events") {
    withStack { stack =>
      fullSession(stack = stack) shouldBe Right(Seq("CurrentProgramSceneChanged", "InputActiveStateChanged"))
      val received = fakeOf(stack).received.map(_.text)
      received.count(_.contains("\"op\":3")) shouldBe 1
      received.count(_.contains("\"op\":8")) shouldBe 1
    }
  }

  test("three clients connected at once each get their own OBS connection, beside another identified one") {
    withStack { stack =>
      val fake = fakeOf(stack)
      // Stands in for the agent's own monitor connection to OBS, so the counts below hold once it exists.
      val monitor = ObsConfig(uri = fake.url, passwordProvider = PasswordProvider.fixed(value = Some(ObsPassword)))
      SttpObsClient.connect(config = monitor) { _ =>
        val identifiedBefore = fake.identifiedConnections
        val askedBefore      = connectionsAskingVersion(fake = fake)
        val connected        = CountDownLatch(3)
        val release          = CountDownLatch(1)
        val clients          = (1 to 3).map { _ =>
          val outcome = CompletableFuture[Either[ObsError, String]]()
          Thread.ofVirtual().start { () =>
            outcome.complete(connect(stack = stack, password = GatewayPassword) { session =>
              val version = session.request(request = GetVersion())
              connected.countDown()
              release.await(TimeoutMillis, TimeUnit.MILLISECONDS): Unit
              version.map(_.obsVersion)
            }.flatten): Unit
          }: Unit
          outcome
        }
        try
          connected.await(TimeoutMillis, TimeUnit.MILLISECONDS) shouldBe true
          identifiedBefore >= 1 shouldBe true
          fake.identifiedConnections shouldBe identifiedBefore + 3
          connectionsAskingVersion(fake = fake) shouldBe askedBefore + 3
        finally release.countDown()
        clients.map(_.get(TimeoutMillis, TimeUnit.MILLISECONDS)) shouldBe Seq.fill(3)(Right("31.1.2"))
        // A client that leaves ends its own OBS connection (SPEC 4.2 rule 8). Identified connections, because the
        // agent's probe never identifies and may still be closing when the counts were taken.
        eventually(deadline = deadline)(fake.identifiedConnections == identifiedBefore) shouldBe true
      } shouldBe Right(())
    }
  }

  test("a wrong gateway password is closed with 4009 and never reaches OBS") {
    withStack { stack =>
      val fake = fakeOf(stack)
      eventually(deadline = deadline)(fake.identifiedConnections >= 1) shouldBe true
      val identified = fake.identifiedConnections
      connect(stack = stack, password = "not-the-gateway-password")(_ => ()) shouldMatch {
        case Left(ObsError.Authentication(_, Some(4009))) =>
      }
      // The agent's monitor is identified. The refused client adds none.
      fake.identifiedConnections shouldBe identified
    }
  }

  test("S3: a stopped agent refuses the client with 503, and the next attempt succeeds when it returns") {
    LocalStack
      .withDoor(gatewayPassword = Sensitive(GatewayPassword), environment = Environment) { door =>
        upgradeStatus(url = door.clientUrl) shouldBe 503
        val agent = door.connectAgent().fold(problem => fail(problem), identity)
        try versionOf(url = door.clientUrl) shouldBe Right("31.1.2")
        finally agent.close()
        upgradeStatus(url = door.clientUrl) shouldBe 503
      }
      .fold(problem => fail(problem), identity)
  }

  test("restarting the fake OBS is recovered without restarting the agent, within 2s") {
    LocalStack
      .withDoor(gatewayPassword = Sensitive(GatewayPassword), environment = Environment) { door =>
        val agent = door.connectAgent().fold(problem => fail(problem), identity)
        try
          versionOf(url = door.clientUrl) shouldBe Right("31.1.2")
          val downAt = System.nanoTime()
          door.fake.stop()
          eventually(deadline = System.currentTimeMillis() + StatusBoundMillis)(
            upgradeStatus(url = door.clientUrl) == 503
          ) shouldBe true
          withinBound(startNanos = downAt)
          val again = rebindObs(fake = door.fake)
          try
            val upAt = System.nanoTime()
            eventually(deadline = System.currentTimeMillis() + StatusBoundMillis)(
              versionOf(url = door.clientUrl).isRight
            ) shouldBe true
            withinBound(startNanos = upAt)
          finally again.close()
        finally agent.close()
      }
      .fold(problem => fail(problem), identity)
  }

  test("S8: neither password appears in anything the stack logs during a run") {
    val frame             = """{"op":6,"d":{"requestType":"GetVersion","requestId":"s8-frame-9c4d"}}"""
    val (captured, lines) = LogCapture.during {
      withStack { stack =>
        fullSession(stack = stack).isRight shouldBe true
        connect(stack = stack, password = "not-the-gateway-password")(_ => ()).isLeft shouldBe true
        val (client, proof, identifyFrame) = openIdentified(stack = stack)
        client.send(text = frame)
        val fake                           = fakeOf(stack)
        eventually(deadline = deadline)(fake.received.exists(_.text == frame)) shouldBe true
        capturedTraffic(fake = fake, proof = proof, identifyFrame = identifyFrame, frame = frame)
      }
    }
    // The capture must see the stack's logs, or the scan below proves nothing.
    lines.exists(_.contains("online; OBS reachable: true")) shouldBe true
    val text = lines.mkString("\n")
    lines.filter(line => line.contains(GatewayPassword) || line.contains(ObsPassword)) shouldBe Vector.empty
    captured.authentications.foreach(authentication => text.contains(authentication) shouldBe false)
    captured.frames.foreach(body => text.contains(body) shouldBe false)
  }

  /** A client that has passed Identify, so a later frame is OBS's to answer. */
  private def identified(stack: RunningStack): WireClient =
    val (client, _, _) = openIdentified(stack = stack)
    client

  private def openIdentified(stack: RunningStack): (WireClient, String, String) =
    val client = WireClient.connect(url = stack.clientUrl)
    val hello  = HandshakeCodec.decodeHello(text = client.nextText()).fold(error => fail(error.toString), identity)
    val proof  = ObsAuthentication.respond(
      password   = Sensitive(GatewayPassword),
      parameters = hello.authentication.getOrElse(fail("the relay's Hello asks for no password")),
    )
    val identifyFrame = s"""{"op":1,"d":{"rpcVersion":1,"authentication":"$proof"}}"""
    client.send(text = identifyFrame)
    HandshakeCodec.decodeIdentified(text = client.nextText()).isRight shouldBe true
    (client, proof, identifyFrame)

  private def capturedTraffic(fake: FakeObsServer, proof: String, identifyFrame: String, frame: String)
    : CapturedSecrets =
    val fromObs         = fake.received.map(_.text)
    val authentications = (fromObs.flatMap(authenticationOf) :+ proof).filter(_.nonEmpty).distinct
    val frames          = (fromObs :+ identifyFrame :+ frame).filter(_.nonEmpty).distinct
    CapturedSecrets(authentications = authentications, frames = frames)

  private def authenticationOf(text: String): Option[String] =
    HandshakeCodec.decodeIdentify(text).toOption.flatMap(_.authentication)

  test("S2: an OBS close code reaches the client unchanged, including 4008 after a second Identify") {
    withStack { stack =>
      val client = identified(stack = stack)
      client.send(text = """{"op":1,"d":{}}""")
      client.awaitClose() shouldBe WireClose(
        code   = 4008,
        reason = "You are already Identified with the obs-websocket server.",
      )
    }
  }

  test("an OBS connection lost without a close frame closes the client with 1012") {
    withStack { stack =>
      val client = identified(stack = stack)
      fakeOf(stack).kill()
      client.awaitClose().code shouldBe 1012
    }
  }

/** One plain-door client that records text frames and the close, for a close code the library does not surface. */
final private class WireClient private extends WebSocketHandler:
  private val texts  = LinkedBlockingQueue[String]()
  private val closed = CompletableFuture[WireClose]()
  private val opened = CompletableFuture[WebSocketContext]()

  override def onOpen(ctx: WebSocketContext): Unit = opened.complete(ctx): Unit

  override def onTextMessage(ctx: WebSocketContext, message: String): Unit = texts.put(message): Unit

  override def onClose(ctx: WebSocketContext, statusCode: Int, reason: String): Unit =
    closed.complete(WireClose(code = statusCode, reason = reason)): Unit

  def send(text: String): Unit = opened.get(WireClient.TimeoutMillis, TimeUnit.MILLISECONDS).send(text)

  def nextText(): String =
    Option(texts.poll(WireClient.TimeoutMillis, TimeUnit.MILLISECONDS))
      .getOrElse(throw AssertionError("no message within the timeout"))

  def awaitClose(): WireClose = closed.get(WireClient.TimeoutMillis, TimeUnit.MILLISECONDS)

private object WireClient:
  private val TimeoutMillis = 10000L

  def connect(url: String): WireClient =
    val client = new WireClient
    Http.webSocketClient.connect(url, client).await: Unit
    client

final private case class WireClose(code: Int, reason: String)

/** Authentication strings and frame bodies from one S8 run. Neither may be printed. */
final private case class CapturedSecrets(authentications: Vector[String], frames: Vector[String]):
  override def toString: String = "CapturedSecrets(<redacted>)"
