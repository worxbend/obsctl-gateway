package com.worxbend.obsctl.agent.application

import com.worxbend.obsctl.agent.{AgentTestDesign, Closed, LoopbackGatewayDialer, ScriptedDataChannel, ScriptedRelay}
import com.worxbend.obsctl.agent.AgentConfigFixture.{AgentText, IdentityPassword, ObsPassword}
import com.worxbend.obsctl.agent.adapter.{RecordingSink, UniObsConnector}
import com.worxbend.obsctl.agent.domain.{
  GatewayDialer,
  GatewayFrameSink,
  GatewayLink,
  GatewayUnreachable,
  ObsConnector,
  ObsFrameSink,
  ObsPipe,
  ObsSessionRequest,
  ObsSight,
  OutboundBound,
}
import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.HandshakeCodec
import com.worxbend.obsctl.protocol.tunnel.{
  AgentMessage,
  ObsStatus,
  RelayMessage,
  SessionFailure,
  SessionId,
  TunnelProtocol,
}
import com.worxbend.obsctl.testkit.{FakeObsServer, FakeObsSettings}
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.time.{Clock, Duration}
import java.util.concurrent.{CompletableFuture, ConcurrentLinkedQueue, CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import scala.collection.mutable.ArrayBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.{Handler, Level, Logger, LogRecord}
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*
import scala.util.Using
import wvlet.uni.test.*

class AgentSessionsTest extends UniTest:
  private val protectedObs = FakeObsSettings.withPassword(password = Sensitive(ObsPassword))

  /** obsctl's mask (F1): general, config, scenes, inputs, outputs and vendor events; scenes is bit 2. */
  private val obsctlSubscriptions = 65615
  private val scenesIntent        = 4L

  private val firstSession  = sessionId(number = 1)
  private val secondSession = sessionId(number = 2)

  private val getVersion = """{ "op":6,"d":{"requestType":"GetVersion",  "requestId":"übung-1","extra":1.50} }"""

  private def sessionId(number: Int): SessionId =
    SessionId.parse(text = f"$number%032x").getOrElse(throw IllegalArgumentException("not a session id"))

  private def openSession(sessionId: SessionId): RelayMessage.OpenSession =
    RelayMessage.OpenSession(sessionId = sessionId, rpcVersion = 1, eventSubscriptions = Some(obsctlSubscriptions))

  private def idleLog: SessionLog =
    SessionLog(interval = Duration.ofHours(1), clock = Clock.systemUTC())

  private def idleSessions(obs: ObsConnector, gateway: GatewayDialer): AgentSessions =
    AgentSessions(obs = obs, gateway = gateway, sessionLog = idleLog)

  private def logged(body: => Unit): Vector[String] =
    val records = ConcurrentLinkedQueue[String]()
    val handler = new Handler:
      setLevel(Level.ALL)
      override def publish(record: LogRecord): Unit = records.add(record.getMessage): Unit
      override def flush(): Unit                    = ()
      override def close(): Unit                    = ()
    val _    = wvlet.uni.log.Logger.rootLogger
    val root = Logger.getLogger("")
    root.addHandler(handler)
    try
      body
      records.asScala.toVector
    finally root.removeHandler(handler)

  /** A port nothing listens on. */
  private def closedPort(): Int = Using.resource(ServerSocket(0))(_.getLocalPort)

  private def withFakeObs[A](settings: FakeObsSettings)(body: FakeObsServer => A): A =
    Using.resource(FakeObsServer.start(settings = settings))(body)

  /** Keeps every control frame the agent sends, starting with `AgentHello`, so a test can scan the JSON itself. */
  private def controlTexts(obsUrl: String, taken: ArrayBuffer[String])(body: ScriptedRelay => Unit): Unit =
    Using.resource(ScriptedRelay.start()) { relay =>
      val gateway = LoopbackGatewayDialer(port = relay.port, certificate = AgentText)
      AgentTestDesign.of(obsUrl = obsUrl, gateway = gateway).run { (control: RelayControl) =>
        control.connect().fold(problem => fail(problem.detail), _ => taken += relay.nextText()): Unit
        body(relay)
      }
    }

  /** The agent, with OBS at `obsUrl`, connected to a fresh scripted relay whose `AgentHello` is already read. */
  private def withAgent[A](obsUrl: String)(body: ScriptedRelay => A): A =
    Using.resource(ScriptedRelay.start()) { relay =>
      val gateway = LoopbackGatewayDialer(port = relay.port, certificate = AgentText)
      withAgentOn(relay = relay, obsUrl = obsUrl, gateway = gateway)(body(relay))
    }

  private def withAgentOn[A](relay: ScriptedRelay, obsUrl: String, gateway: GatewayDialer)(body: => A): A =
    AgentTestDesign.of(obsUrl = obsUrl, gateway = gateway).run { (control: RelayControl) =>
      control.connect().fold(unreachable => fail(unreachable.detail), _ => relay.nextMessage()): Unit
      body
    }

  /** Opens `sessionId` and returns its data channel once the agent said `SessionReady`. */
  private def bridged(relay: ScriptedRelay, sessionId: SessionId): ScriptedDataChannel =
    relay.send(message = openSession(sessionId = sessionId))
    relay.nextMessage() shouldBe AgentMessage.SessionReady(sessionId = sessionId, negotiatedRpcVersion = 1)
    relay.nextDataChannel()

  /** The monitor keeps one identified connection for the life of the agent. */
  private def awaitMonitor(fake: FakeObsServer): Unit =
    eventually(fake.identifiedConnections >= 1) shouldBe true

  private def eventually(condition: => Boolean): Boolean =
    val deadline = System.nanoTime() + 5_000_000_000L
    while !condition && System.nanoTime() < deadline do Thread.sleep(10)
    condition

  test("frames from the relay reach OBS unchanged") {
    withFakeObs(settings = protectedObs) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        bridged(relay = relay, sessionId = firstSession).send(text = getVersion)
        eventually(fake.received.exists(_.text == getVersion)) shouldBe true
      }
    }
  }

  test("frames from OBS reach the relay unchanged, and OBS's Hello and Identified are not forwarded") {
    withFakeObs(settings = protectedObs) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        val channel = bridged(relay = relay, sessionId = firstSession)
        // A client of its own sees the frames exactly as OBS sends them.
        val direct  = RecordingSink()
        val request = ObsSessionRequest(rpcVersion = 1, eventSubscriptions = Some(obsctlSubscriptions.toLong))
        UniObsConnector(url = fake.url, password = Sensitive(ObsPassword), timeout = 5.seconds)
          .open(request = request, sink = direct)
          .fold(failure => fail(s"the direct client could not open: $failure"), _.send(frame = getVersion))
        channel.send(text = getVersion)
        // Hello and Identified would have come first.
        channel.nextFrame() shouldBe direct.nextFrame()
        val event = """{"sceneName":"Zürich"}"""
        fake.emit(eventType = "CurrentProgramSceneChanged", eventIntent = scenesIntent, eventData = event) shouldBe 2
        channel.nextFrame() shouldBe direct.nextFrame()
      }
    }
  }

  test("SessionReady comes after the data channel is open, which names the session") {
    withFakeObs(settings = protectedObs) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        relay.send(message = openSession(sessionId = firstSession))
        val ready = relay.nextMessage()
        // The scripted relay records a data channel at its upgrade request, before the agent's dial can return.
        relay.hasNoNewDataChannel shouldBe false
        ready shouldBe AgentMessage.SessionReady(sessionId = firstSession, negotiatedRpcVersion = 1)
        val channel = relay.nextDataChannel()
        channel.sessionHeader shouldBe Some(firstSession.text)
        channel.certificateHeader shouldBe Some(AgentText)
      }
    }
  }

  test("an Identify without eventSubscriptions stays without it towards OBS") {
    withFakeObs(settings = protectedObs) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        relay.send(message =
          RelayMessage.OpenSession(sessionId = firstSession, rpcVersion = 1, eventSubscriptions = None)
        )
        relay.nextMessage() shouldBe AgentMessage.SessionReady(sessionId = firstSession, negotiatedRpcVersion = 1)
        // The monitor's Identify subscribes to nothing. The session's is the one that leaves the field out.
        val identify = fake.received
          .map(_.text)
          .find(text => HandshakeCodec.decodeIdentify(text).exists(_.eventSubscriptions.isEmpty))
          .getOrElse(fail("OBS received no Identify without eventSubscriptions"))
        identify shouldNotContain "eventSubscriptions"
        HandshakeCodec.decodeIdentify(identify).map(_.eventSubscriptions) shouldBe Right(None)
      }
    }
  }

  test("a successful session, a failed session, and the control JSON the agent produces omit the OBS password") {
    val control = ArrayBuffer.empty[String]
    val lines   = logged {
      withFakeObs(settings = protectedObs) { fake =>
        controlTexts(obsUrl = fake.url, taken = control) { relay =>
          relay.send(message = openSession(sessionId = firstSession))
          val ready = relay.nextText()
          control += ready: Unit
          AgentMessage.fromJson(text = ready) shouldBe
            Right(AgentMessage.SessionReady(sessionId = firstSession, negotiatedRpcVersion = 1))
        }
      }
      withFakeObs(settings = FakeObsSettings.withPassword(password = Sensitive("another-obs-password"))) { fake =>
        controlTexts(obsUrl = fake.url, taken = control) { relay =>
          relay.send(message = openSession(sessionId = secondSession))
          val refused = relay.nextText()
          control += refused: Unit
          AgentMessage.fromJson(text = refused) shouldBe Right(
            AgentMessage.SessionFailed(sessionId = secondSession, reason = SessionFailure.ObsAuthFailed)
          )
        }
      }
    }
    val text = (lines ++ control).mkString("\n")
    text.contains(ObsPassword) shouldBe false
  }

  test("a wrong local OBS password reports ObsAuthFailed and opens no data channel") {
    withFakeObs(settings = FakeObsSettings.withPassword(password = Sensitive("another-obs-password"))) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        relay.send(message = openSession(sessionId = firstSession))
        relay.nextMessage() shouldBe
          AgentMessage.SessionFailed(sessionId = firstSession, reason = SessionFailure.ObsAuthFailed)
        relay.hasNoNewDataChannel shouldBe true
      }
    }
  }

  test("an OBS that cannot be reached reports ObsUnreachable") {
    withAgent(obsUrl = s"ws://127.0.0.1:${closedPort()}") { relay =>
      relay.send(message = openSession(sessionId = firstSession))
      relay.nextMessage() shouldBe
        AgentMessage.SessionFailed(sessionId = firstSession, reason = SessionFailure.ObsUnreachable)
    }
  }

  test("an rpcVersion OBS refuses reports ObsRejected") {
    withFakeObs(settings = protectedObs) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        relay.send(message =
          RelayMessage.OpenSession(sessionId = firstSession, rpcVersion = 2, eventSubscriptions = None)
        )
        relay.nextMessage() shouldBe
          AgentMessage.SessionFailed(sessionId = firstSession, reason = SessionFailure.ObsRejected)
      }
    }
  }

  test("a data channel that cannot be opened reports Internal and closes the OBS connection") {
    withFakeObs(settings = protectedObs) { fake =>
      Using.resource(ScriptedRelay.start()) { relay =>
        val gateway = ControlOnlyDialer(control = LoopbackGatewayDialer(port = relay.port, certificate = AgentText))
        withAgentOn(relay = relay, obsUrl = fake.url, gateway = gateway) {
          awaitMonitor(fake  = fake)
          relay.send(message = openSession(sessionId = firstSession))
          relay.nextMessage() shouldBe
            AgentMessage.SessionFailed(sessionId = firstSession, reason = SessionFailure.Internal)
          eventually(fake.openConnections == 1) shouldBe true
        }
      }
    }
  }

  test("CancelSession closes the OBS connection and the data channel") {
    withFakeObs(settings = protectedObs) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        awaitMonitor(fake = fake)
        val channel = bridged(relay = relay, sessionId = firstSession)
        eventually(fake.identifiedConnections == 2) shouldBe true
        relay.send(message = RelayMessage.CancelSession(sessionId = firstSession))
        eventually(fake.openConnections == 1) shouldBe true
        channel.awaitClose() shouldBe Closed(code = 1000, reason = "session cancelled")
      }
    }
  }

  test("an OBS close ends the data channel with OBS's close code") {
    withFakeObs(settings = protectedObs) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        val channel = bridged(relay = relay, sessionId = firstSession)
        fake.closeConnections(code = 4011, reason = "forced")
        relay.nextMessage() shouldBe
          AgentMessage.SessionEnded(sessionId = firstSession, code = Some(4011), reason = "forced")
        channel.awaitClose() shouldBe Closed(code = 4011, reason = "forced")
      }
    }
  }

  test("an OBS that drops the connection ends the data channel with 1001, which the client can send") {
    withFakeObs(settings = protectedObs) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        val channel = bridged(relay = relay, sessionId = firstSession)
        fake.kill()
        relay.nextMessage() shouldMatch {
          case AgentMessage.SessionEnded(sessionId, None, _) if sessionId == firstSession =>
        }
        channel.awaitClose().code shouldBe 1001
      }
    }
  }

  test("a closed data channel ends the OBS connection") {
    withFakeObs(settings = protectedObs) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        awaitMonitor(fake = fake)
        val channel = bridged(relay = relay, sessionId = firstSession)
        eventually(fake.identifiedConnections == 2) shouldBe true
        channel.close(code = 1000, reason = "client left")
        eventually(fake.openConnections == 1) shouldBe true
      }
    }
  }

  test("a binary frame on the data channel closes both sides with 1008") {
    withFakeObs(settings = protectedObs) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        awaitMonitor(fake        = fake)
        val channel        = bridged(relay = relay, sessionId = firstSession)
        channel.sendBinary(bytes = Array[Byte](1, 2, 3))
        channel.awaitClose().code shouldBe 1008
        eventually(fake.openConnections == 1) shouldBe true
      }
    }
  }

  test("two sessions run side by side, each on its own OBS connection, and one ending leaves the other") {
    withFakeObs(settings = protectedObs) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        awaitMonitor(fake  = fake)
        relay.send(message = openSession(sessionId = firstSession))
        relay.send(message = openSession(sessionId = secondSession))
        Set(relay.nextMessage(), relay.nextMessage()) shouldBe Set(
          AgentMessage.SessionReady(sessionId = firstSession, negotiatedRpcVersion  = 1),
          AgentMessage.SessionReady(sessionId = secondSession, negotiatedRpcVersion = 1),
        )
        val channels = Seq(relay.nextDataChannel(), relay.nextDataChannel()).map(c => c.sessionHeader -> c).toMap
        eventually(fake.identifiedConnections == 3) shouldBe true
        channels(Some(firstSession.text)).close(code = 1000, reason = "client left")
        eventually(fake.openConnections == 2) shouldBe true
        val survivor = channels(Some(secondSession.text))
        survivor.send(text = getVersion)
        survivor.nextFrame() shouldContain "\"requestId\":\"übung-1\""
      }
    }
  }

  test("a defect after SessionReady does not send SessionFailed") {
    val pipe     = HeldPipe(queuedBytes = 0L)
    val messages = CopyOnWriteArrayList[AgentMessage]()
    val sessions = idleSessions(
      obs     = FixedObs(pipe = pipe),
      gateway = DataLinkDialer(link = HeldLink(queuedBytes = 0L), beforeReturn = () => ()),
    )
    sessions.open(
      request = openSession(sessionId = firstSession),
      reply   = message =>
        messages.add(message): Unit
        if message.isInstanceOf[AgentMessage.SessionReady] then throw IllegalStateException("defect after ready"),
    )
    pipe.closed.get(5, TimeUnit.SECONDS): Unit
    messages.asScala.toVector.exists(_.isInstanceOf[AgentMessage.SessionFailed]) shouldBe false
    messages.asScala.toVector shouldBe Vector(
      AgentMessage.SessionReady(sessionId = firstSession, negotiatedRpcVersion = 1)
    )
  }

  test("OBS closing after Identified and before SessionReady sends SessionFailed and closes the data channel") {
    val sinkReady = CountDownLatch(1)
    val obs       = ClosingObs(sinkReady = sinkReady)
    val link      = HeldLink(queuedBytes = 0L)
    val messages  = CopyOnWriteArrayList[AgentMessage]()
    val sessions  = idleSessions(obs = obs, gateway = DataLinkDialer(link = link, beforeReturn = obs.closeFromObs))
    sessions.open(request = openSession(sessionId = firstSession), reply = message => messages.add(message): Unit)
    sinkReady.await(5, TimeUnit.SECONDS) shouldBe true
    eventually(messages.asScala.exists(_.isInstanceOf[AgentMessage.SessionFailed])) shouldBe true
    messages.asScala.toVector shouldBe Vector(
      AgentMessage.SessionFailed(sessionId = firstSession, reason = SessionFailure.ObsUnreachable)
    )
    link.closed.get(5, TimeUnit.SECONDS) shouldBe 1001
  }

  test("OBS closing during the data dial, when that dial then fails, sends SessionFailed and not SessionReady") {
    val sinkReady = CountDownLatch(1)
    val obs       = ClosingObs(sinkReady = sinkReady)
    val messages  = CopyOnWriteArrayList[AgentMessage]()
    val sessions  = idleSessions(obs = obs, gateway = FailingDataDialer(beforeReturn = obs.closeFromObs))
    sessions.open(request = openSession(sessionId = firstSession), reply = message => messages.add(message): Unit)
    sinkReady.await(5, TimeUnit.SECONDS) shouldBe true
    eventually(messages.asScala.exists(_.isInstanceOf[AgentMessage.SessionFailed])) shouldBe true
    messages.asScala.toVector shouldBe Vector(
      AgentMessage.SessionFailed(sessionId = firstSession, reason = SessionFailure.ObsUnreachable)
    )
  }

  test("CancelSession while OBS is still opening does not send SessionReady") {
    val entered  = CountDownLatch(1)
    val release  = CountDownLatch(1)
    val pipe     = HeldPipe(queuedBytes = 0L)
    val messages = CopyOnWriteArrayList[AgentMessage]()
    val sessions = idleSessions(
      obs     = BlockingObs(entered = entered, release = release, pipe = pipe),
      gateway = DataLinkDialer(link = HeldLink(queuedBytes = 0L), beforeReturn = () => ()),
    )
    sessions.open(request = openSession(sessionId = firstSession), reply = message => messages.add(message): Unit)
    entered.await(5, TimeUnit.SECONDS) shouldBe true
    sessions.cancel(sessionId = firstSession)
    release.countDown()
    pipe.closed.get(5, TimeUnit.SECONDS): Unit
    messages.asScala.toVector.exists(_.isInstanceOf[AgentMessage.SessionReady]) shouldBe false
  }

  test("a frame is not queued toward OBS once the bound is reached") {
    val sent     = AtomicInteger(0)
    val pipe     = CountingPipe(queuedBytes = OutboundBound.MaxQueuedBytes, sent = sent)
    val ready    = CountDownLatch(1)
    val dialer   = CapturingDialer(link = HeldLink(queuedBytes = 0L))
    val sessions = idleSessions(obs = FixedObs(pipe = pipe), gateway = dialer)
    sessions.open(
      request = openSession(sessionId = firstSession),
      reply   = {
        case _: AgentMessage.SessionReady => ready.countDown()
        case _                            => ()
      },
    )
    ready.await(5, TimeUnit.SECONDS) shouldBe true
    dialer.sink.received(link = dialer.link, frame = "x")
    pipe.closed.get(5, TimeUnit.SECONDS) shouldBe 1001
    sent.get() shouldBe 0
  }

  test("frames OBS sends before the data channel is open are not buffered past the bound") {
    val pipe     = HeldPipe(queuedBytes = 0L)
    val messages = CopyOnWriteArrayList[AgentMessage]()
    val frame    = "z" * (OutboundBound.MaxQueuedBytes.toInt + 1)
    val sessions = idleSessions(
      obs     = EarlyFlood(pipe = pipe, frame = frame),
      gateway = DataLinkDialer(link = HeldLink(queuedBytes = 0L), beforeReturn = () => ()),
    )
    sessions.open(request = openSession(sessionId = firstSession), reply = message => messages.add(message): Unit)
    pipe.closed.get(5, TimeUnit.SECONDS) shouldBe 1001
    messages.asScala.toVector shouldBe Vector.empty
  }

  test("a full queue toward the relay closes the data channel") {
    withFakeObs(settings = protectedObs) { fake =>
      withAgent(obsUrl = fake.url) { relay =>
        awaitMonitor(fake = fake)
        val channel = bridged(relay = relay, sessionId = firstSession)
        val resting = fake.openConnections - 1
        val blob    = "q" * 30000
        channel.holdIncoming()
        try
          var sent = 0
          while fake.openConnections > resting && sent < 500 do
            fake.emit(
              eventType   = "CurrentProgramSceneChanged",
              eventIntent = scenesIntent,
              eventData   = s"""{"sceneName":"$blob"}""",
            ): Unit
            sent += 1
          fake.openConnections shouldBe resting
        finally channel.releaseIncoming()
        channel.awaitClose() shouldBe Closed(code = 1001, reason = OutboundBound.FullReason)
      }
    }
  }

  test("shutting the agent down closes its sessions with 1001") {
    withFakeObs(settings = protectedObs) { fake =>
      Using.resource(ScriptedRelay.start()) { relay =>
        val gateway = LoopbackGatewayDialer(port = relay.port, certificate = AgentText)
        val channel = withAgentOn(relay = relay, obsUrl = fake.url, gateway = gateway) {
          bridged(relay = relay, sessionId = firstSession)
        }
        channel.awaitClose().code shouldBe 1001
        eventually(fake.openConnections == 0) shouldBe true
      }
    }
  }

  test("an OBS authentication failure is logged with the session id and the reason") {
    val heard    = CountDownLatch(1)
    val messages = CopyOnWriteArrayList[AgentMessage]()
    val lines    = logged {
      idleSessions(obs = AuthFailObs(), gateway = FailingDataDialer(beforeReturn = () => ())).open(
        request = openSession(sessionId = firstSession),
        reply   = message =>
          messages.add(message): Unit
          heard.countDown(),
      )
      heard.await(5, TimeUnit.SECONDS) shouldBe true
    }
    messages.asScala.toVector shouldBe Vector(
      AgentMessage.SessionFailed(sessionId = firstSession, reason = SessionFailure.ObsAuthFailed)
    )
    lines.exists { line =>
      line.contains(s"session=${firstSession.text}") && line.contains("reason=ObsAuthFailed") &&
      line.contains("refusal.ObsAuthFailed=1") && !line.contains("caller=")
    } shouldBe true
    val text = lines.mkString
    text shouldNotContain ObsPassword
    text shouldNotContain IdentityPassword
  }

  test("a frame equal to the OBS password is counted under the session id and stays out of the log") {
    val pipe     = HeldPipe(queuedBytes = 0L)
    val dialer   = CapturingDialer(link = HeldLink(queuedBytes = 0L))
    val ready    = CountDownLatch(1)
    val sessions = idleSessions(obs = FixedObs(pipe = pipe), gateway = dialer)
    val lines    = logged {
      sessions.open(
        request = openSession(sessionId = firstSession),
        reply   = {
          case _: AgentMessage.SessionReady => ready.countDown()
          case _                            => ()
        },
      )
      ready.await(5, TimeUnit.SECONDS) shouldBe true
      dialer.sink.received(link = dialer.link, frame = ObsPassword)
      sessions.cancel(sessionId = firstSession)
      pipe.closed.get(5, TimeUnit.SECONDS): Unit
    }
    val bytes = ObsPassword.getBytes(StandardCharsets.UTF_8).length.toLong
    lines.exists { line =>
      line.contains(s"session=${firstSession.text}") && line.contains("event=ended") && line.contains("frames=1") &&
      line.contains(s"bytes=$bytes")
    } shouldBe true
    val text = lines.mkString
    text shouldNotContain ObsPassword
    text shouldNotContain IdentityPassword
  }

/** An identified OBS connection whose close the test waits for. */
final private class HeldPipe(val queuedBytes: Long) extends ObsPipe:
  val closed = CompletableFuture[Int]()

  def negotiatedRpcVersion: Int = 1

  def send(frame: String): Unit = ()

  def close(code: Int, reason: String): Unit = closed.complete(code): Unit

/** Counts `send` so a test can see that a full queue never handed the frame on. */
final private class CountingPipe(val queuedBytes: Long, sent: AtomicInteger) extends ObsPipe:
  val closed = CompletableFuture[Int]()

  def negotiatedRpcVersion: Int = 1

  def send(frame: String): Unit = sent.incrementAndGet(): Unit

  def close(code: Int, reason: String): Unit = closed.complete(code): Unit

/** A data channel whose close the test waits for. */
final private class HeldLink(val queuedBytes: Long) extends GatewayLink:
  val closed = CompletableFuture[Int]()

  def send(frame: String): Unit = ()

  def close(code: Int, reason: String): Unit = closed.complete(code): Unit

/** `open` fails authentication and never dials. */
final private class AuthFailObs extends ObsConnector:
  def open(request: ObsSessionRequest, sink: ObsFrameSink): Either[SessionFailure, ObsPipe] =
    Left(SessionFailure.ObsAuthFailed)

  def watch(sink: ObsFrameSink): Either[SessionFailure, ObsSight] = Left(SessionFailure.ObsUnreachable)

  def probe(): ObsStatus = ObsConnector.Unreachable

/** `open` returns `pipe` at once. */
final private class FixedObs(pipe: ObsPipe) extends ObsConnector:
  def open(request: ObsSessionRequest, sink: ObsFrameSink): Either[SessionFailure, ObsPipe] = Right(pipe)

  def watch(sink: ObsFrameSink): Either[SessionFailure, ObsSight] = Left(SessionFailure.ObsUnreachable)

  def probe(): ObsStatus = ObsConnector.Unreachable

/** Blocks inside `open` until the test releases it, after signalling that it has entered. */
final private class BlockingObs(entered: CountDownLatch, release: CountDownLatch, pipe: ObsPipe) extends ObsConnector:
  def open(request: ObsSessionRequest, sink: ObsFrameSink): Either[SessionFailure, ObsPipe] =
    entered.countDown()
    release.await(5, TimeUnit.SECONDS): Unit
    Right(pipe)

  def watch(sink: ObsFrameSink): Either[SessionFailure, ObsSight] = Left(SessionFailure.ObsUnreachable)

  def probe(): ObsStatus = ObsConnector.Unreachable

/** Records the sink, then returns an identified pipe. `closeFromObs` ends that connection. */
final private class ClosingObs(sinkReady: CountDownLatch) extends ObsConnector:
  @volatile private var sink: Option[ObsFrameSink] = None

  def open(request: ObsSessionRequest, sink: ObsFrameSink): Either[SessionFailure, ObsPipe] =
    this.sink = Some(sink)
    sinkReady.countDown()
    Right(HeldPipe(queuedBytes = 0L))

  def watch(sink: ObsFrameSink): Either[SessionFailure, ObsSight] = Left(SessionFailure.ObsUnreachable)

  def closeFromObs(): Unit =
    sink.foreach(_.closed(code = 1001, reason = "obs gone"))

  def probe(): ObsStatus = ObsConnector.Unreachable

/** Delivers one OBS frame before `open` returns, while the data channel is still absent. */
final private class EarlyFlood(pipe: ObsPipe, frame: String) extends ObsConnector:
  def open(request: ObsSessionRequest, sink: ObsFrameSink): Either[SessionFailure, ObsPipe] =
    sink.received(frame = frame)
    Right(pipe)

  def watch(sink: ObsFrameSink): Either[SessionFailure, ObsSight] = Left(SessionFailure.ObsUnreachable)

  def probe(): ObsStatus = ObsConnector.Unreachable

/** Keeps the data-channel sink so a test can play a frame into the session. */
final private class CapturingDialer(val link: GatewayLink) extends GatewayDialer:
  private val kept = java.util.concurrent.atomic.AtomicReference[Option[GatewayFrameSink]](None)

  def sink: GatewayFrameSink = kept.get().getOrElse(throw AssertionError("the data channel was not dialed"))

  def dial(
    route:   String,
    headers: Map[String, String],
    sink:    GatewayFrameSink,
  ): Either[GatewayUnreachable, GatewayLink] =
    if route == TunnelProtocol.Routes.Data then
      kept.set(Some(sink))
      Right(link)
    else Left(GatewayUnreachable(detail = "no control route"))

/** Dials the data channel to `link`. `beforeReturn` runs while the dial is still in progress. */
final private class DataLinkDialer(link: GatewayLink, beforeReturn: () => Unit) extends GatewayDialer:
  def dial(
    route:   String,
    headers: Map[String, String],
    sink:    GatewayFrameSink,
  ): Either[GatewayUnreachable, GatewayLink] =
    if route == TunnelProtocol.Routes.Data then
      beforeReturn()
      Right(link)
    else Left(GatewayUnreachable(detail = "no control route"))

/** The data dial fails after `beforeReturn`, which is where OBS can close during the attempt. */
final private class FailingDataDialer(beforeReturn: () => Unit) extends GatewayDialer:
  def dial(
    route:   String,
    headers: Map[String, String],
    sink:    GatewayFrameSink,
  ): Either[GatewayUnreachable, GatewayLink] =
    if route == TunnelProtocol.Routes.Data then
      beforeReturn()
      Left(GatewayUnreachable(detail = "data route refused"))
    else Left(GatewayUnreachable(detail = "no control route"))

/** Dials the control channel through `control` and refuses every data channel, as a relay without the route would. */
final private class ControlOnlyDialer(control: GatewayDialer) extends GatewayDialer:
  def dial(
    route:   String,
    headers: Map[String, String],
    sink:    GatewayFrameSink,
  ): Either[GatewayUnreachable, GatewayLink] =
    if route == TunnelProtocol.Routes.Data then Left(GatewayUnreachable(detail = "no data route"))
    else control.dial(route = route, headers = headers, sink = sink)
