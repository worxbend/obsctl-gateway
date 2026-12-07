package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{AuthenticationParameters, Challenge, ObsAuthentication, PasswordVerifier, Salt}
import com.worxbend.obsctl.protocol.tunnel.{RelayMessage, SessionFailure, SessionId}
import com.worxbend.obsctl.relay.RelayConfigFixture.{load, ExampleYaml, Password}
import com.worxbend.obsctl.relay.adapter.FixedRelayConfigSource
import com.worxbend.obsctl.relay.domain.{
  ClientConnection,
  ClientHandshake,
  ClientSession,
  ControlChannel,
  DataChannel,
  IdentifiedClient,
  ObsVersions,
  UpstreamSession,
}
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.time.{Clock, Duration}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, LinkedBlockingQueue, TimeUnit}
import java.util.logging.{Handler, Level, Logger, LogRecord}
import scala.jdk.CollectionConverters.*
import wvlet.uni.test.*

class AgentSessionsTest extends UniTest:
  private val TimeoutMillis = 5000L

  /** Waits for the next item, since `ready` and the timeout run on threads of their own. */
  private def next[A](queue: LinkedBlockingQueue[A], what: String): A =
    Option(queue.poll(TimeoutMillis, TimeUnit.MILLISECONDS)).getOrElse(throw AssertionError(s"no $what"))

  final private class FakeSession extends ClientSession:
    val heard: LinkedBlockingQueue[String] = LinkedBlockingQueue()

    def ready(negotiatedRpcVersion: Int): Unit = heard.put(s"ready $negotiatedRpcVersion")

    def failed(): Unit = heard.put("failed")

    def deliver(frame: String): Unit = heard.put(s"deliver $frame")

    def upstreamClosed(code: Int, reason: String): Unit = heard.put(s"closed $code $reason")

    def nextHeard(): String = next(queue = heard, what = "session event")

  final private class FakeControl extends ControlChannel:
    val sent: LinkedBlockingQueue[RelayMessage] = LinkedBlockingQueue()

    def send(message: RelayMessage): Unit = sent.put(message)

    def close(code: Int, reason: String): Unit = ()

    def nextSent(): RelayMessage = next(queue = sent, what = "control message")

  final private class FakeData extends DataChannel:
    val heard: LinkedBlockingQueue[String] = LinkedBlockingQueue()

    def send(frame: String): Unit = heard.put(s"send $frame")

    def close(code: Int, reason: String): Unit = heard.put(s"close $code $reason")

    def nextHeard(): String = next(queue = heard, what = "data channel event")

  private val client = IdentifiedClient(rpcVersion = 1, eventSubscriptions = Some(65615L))

  private def newSessions(yaml: String): AgentSessions =
    AgentSessions(
      configuration = FixedRelayConfigSource(config = load(yaml = yaml)),
      random        = SecureRandom(),
      sessionLog    = SessionLog(interval = Duration.ofHours(1), clock = Clock.systemUTC()),
    )

  private def captured[A](body: => A): (A, Vector[String]) =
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
      val value = body
      (value, records.asScala.toVector)
    finally root.removeHandler(handler)

  /** Sessions with a greeted control channel, and one session opened through them. */
  final private case class Opened(
    sessions:  AgentSessions,
    control:   FakeControl,
    session:   FakeSession,
    sessionId: SessionId,
    upstream:  UpstreamSession,
  )

  private def openOne(yaml: String): Opened =
    val sessions = newSessions(yaml = yaml)
    val control  = FakeControl()
    sessions.greeted(channel = control)
    val session  = FakeSession()
    val upstream = sessions.open(client = client, session = session)
    control.nextSent() match
      case RelayMessage.OpenSession(sessionId, _, _) =>
        Opened(sessions = sessions, control = control, session = session, sessionId = sessionId, upstream = upstream)
      case other => throw AssertionError(s"expected OpenSession, got $other")

  private def openOne(): Opened = openOne(yaml = ExampleYaml)

  /** Claims and attaches a data channel, then answers `SessionReady`: the session is paired. */
  private def pair(opened: Opened): FakeData =
    val data = FakeData()
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe true
    opened.sessions.attach(sessionId       = opened.sessionId, channel              = data)
    opened.sessions.sessionReady(sessionId = opened.sessionId, negotiatedRpcVersion = 1)
    opened.session.nextHeard() shouldBe "ready 1"
    data

  test("open sends OpenSession with the client's rpcVersion and eventSubscriptions, and a new id each time") {
    val sessions = newSessions(yaml = ExampleYaml)
    val control  = FakeControl()
    sessions.greeted(channel = control)
    val _        = sessions.open(client = client, session = FakeSession())
    val _        = sessions.open(client = client.copy(eventSubscriptions = None), session = FakeSession())
    val messages = Seq(control.nextSent(), control.nextSent())
    messages shouldMatch {
      case Seq(RelayMessage.OpenSession(first, 1, Some(65615L)), RelayMessage.OpenSession(second, 1, None)) =>
        first shouldNotBe second
    }
  }

  test("without a control channel, or after it is lost, a session fails at once") {
    val sessions = newSessions(yaml = ExampleYaml)
    val control  = FakeControl()
    sessions.greeted(channel = control)
    sessions.lost(channel    = control)
    val session  = FakeSession()
    val _        = sessions.open(client = client, session = session)
    session.nextHeard() shouldBe "failed"
    control.sent.isEmpty shouldBe true
  }

  test("eventSubscriptions beyond 32 bits reach OpenSession unchanged") {
    val sessions = newSessions(yaml = ExampleYaml)
    val control  = FakeControl()
    sessions.greeted(channel = control)
    val _        = sessions.open(client = client.copy(eventSubscriptions = Some(1L << 40)), session = FakeSession())
    control.nextSent() shouldMatch { case RelayMessage.OpenSession(_, 1, Some(mask)) => mask shouldBe (1L << 40) }
  }

  test("SessionReady after the data channel opened makes the client ready") {
    val opened = openOne()
    val _      = pair(opened = opened)
  }

  test("SessionReady heard before the relay saw the data channel open still pairs the session") {
    val opened = openOne()
    val data   = FakeData()
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe true
    opened.sessions.sessionReady(sessionId = opened.sessionId, negotiatedRpcVersion = 1)
    opened.session.heard.isEmpty shouldBe true
    opened.sessions.attach(sessionId = opened.sessionId, channel = data)
    opened.session.nextHeard() shouldBe "ready 1"
  }

  test("SessionReady before any data channel claimed the session fails it and cancels it (rule 2)") {
    val opened = openOne()
    opened.sessions.sessionReady(sessionId = opened.sessionId, negotiatedRpcVersion = 1)
    opened.session.nextHeard() shouldBe "failed"
    opened.control.nextSent() shouldBe RelayMessage.CancelSession(sessionId = opened.sessionId)
  }

  test("a waiting session is claimed once; an unknown one never") {
    val opened = openOne()
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe true
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe false
    opened.sessions.claim(sessionId = SessionId.generate(random = SecureRandom())) shouldBe false
  }

  test("SessionFailed fails the client, cancels the session at the agent and closes its data channel") {
    val opened = openOne()
    val data   = FakeData()
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe true
    opened.sessions.attach(sessionId        = opened.sessionId, channel = data)
    opened.sessions.sessionFailed(sessionId = opened.sessionId, reason  = SessionFailure.ObsUnreachable)
    opened.session.nextHeard() shouldBe "failed"
    opened.control.nextSent() shouldBe RelayMessage.CancelSession(sessionId = opened.sessionId)
    data.nextHeard() shouldBe "close 1000 the session was cancelled"
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe false
  }

  test("no SessionReady within the budget fails the client and cancels the session; its id cannot be claimed") {
    val opened = openOne(yaml = ExampleYaml.replace("session_open_timeout_ms: 2000", "session_open_timeout_ms: 50"))
    opened.session.nextHeard() shouldBe "failed"
    opened.control.nextSent() shouldBe RelayMessage.CancelSession(sessionId = opened.sessionId)
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe false
  }

  /** `OpenSession` blocks in `send`, so the budget can be observed only if it was armed before that send. */
  final private class BlockingControl extends ControlChannel:
    private val gate                            = CountDownLatch(1)
    private val cancelled                       = CountDownLatch(1)
    val sent: LinkedBlockingQueue[RelayMessage] = LinkedBlockingQueue()

    def send(message: RelayMessage): Unit =
      sent.put(message)
      message match
        case _: RelayMessage.OpenSession =>
          val _ = gate.await(TimeoutMillis, TimeUnit.MILLISECONDS)
        case _: RelayMessage.CancelSession => cancelled.countDown()
        case _                             => ()

    def close(code: Int, reason: String): Unit = ()

    def release(): Unit = gate.countDown()

    def awaitCancel(): Boolean = cancelled.await(TimeoutMillis, TimeUnit.MILLISECONDS)

  test("the session-open budget runs even when sending OpenSession does not return") {
    val sessions =
      newSessions(yaml = ExampleYaml.replace("session_open_timeout_ms: 2000", "session_open_timeout_ms: 40"))
    val control = BlockingControl()
    sessions.greeted(channel = control)
    val session = FakeSession()
    val opening = Thread.ofVirtual().start(() => sessions.open(client = client, session = session): Unit)
    try
      Option(session.heard.poll(300, TimeUnit.MILLISECONDS)) shouldBe Some("failed")
      control.awaitCancel() shouldBe true
    finally
      control.release()
      val _ = opening.join(TimeoutMillis)
  }

  test("a handshake refusal while OpenSession send has not returned keeps that session id and the caller") {
    val random         = SecureRandom()
    val verifier       = PasswordVerifier(password = Sensitive(Password), salt = Salt.random(random = random))
    val challenge      = Challenge.random(random = random)
    val authentication = ObsAuthentication.respond(
      password   = Sensitive(Password),
      parameters = AuthenticationParameters(challenge = challenge, salt = verifier.salt),
    )
    val identify =
      s"""{"op":1,"d":{"rpcVersion":1,"authentication":"$authentication","eventSubscriptions":33}}"""
    val versions = ObsVersions(obsStudioVersion = None, obsWebSocketVersion = "5.5.4", rpcVersion = 1)
    val log      = SessionLog(interval = Duration.ofHours(1), clock = Clock.systemUTC())
    val sessions = AgentSessions(
      configuration = FixedRelayConfigSource(config =
        load(yaml = ExampleYaml.replace("session_open_timeout_ms: 2000", "session_open_timeout_ms: 40"))
      ),
      random     = SecureRandom(),
      sessionLog = log,
    )
    val control = BlockingControl()
    sessions.greeted(channel = control)
    final class NotedConnection extends ClientConnection:
      val closes = LinkedBlockingQueue[Int]()

      def send(frame: String): Unit = ()

      def close(code: Int, reason: String): Unit = closes.put(code)

      def identified(): Unit = ()
    val connection = NotedConnection()
    val handshake  = HandshakeSession.begin(
      start              = ClientHandshake.start(versions = versions, password = verifier, challenge = challenge),
      connection         = connection,
      opener             = sessions,
      caller             = "192.0.2.7",
      identifyTimeout    = Duration.ofMinutes(5),
      outboundLimitBytes = 1_000_000,
      sessionLog         = log,
    )
    val (sessionId, lines) = captured {
      val opening = Thread.ofVirtual().start(() => handshake.received(frame = identify))
      try
        val id = next(queue = control.sent, what = "control message") match
          case RelayMessage.OpenSession(id, _, _) => id
          case other                              => throw AssertionError(s"expected OpenSession, got $other")
        next(queue = connection.closes, what = "close") shouldBe 1011
        id
      finally
        control.release()
        val _ = opening.join(TimeoutMillis)
    }
    val refusals = lines.filter(_.contains("event=refused"))
    refusals.size shouldBe 1
    val refusal = refusals.head
    refusal shouldContain s"session=${sessionId.text}"
    refusal shouldContain "caller=192.0.2.7"
    val text = lines.mkString
    text shouldNotContain Password
    text shouldNotContain authentication
  }

  test("a channel that opens after its session ended is closed") {
    val opened = openOne()
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe true
    opened.sessions.sessionFailed(sessionId = opened.sessionId, reason  = SessionFailure.Timeout)
    val late  = FakeData()
    opened.sessions.attach(sessionId        = opened.sessionId, channel = late)
    late.nextHeard() shouldBe "close 1000 the session was cancelled"
  }

  test("a claimed data channel closes with 1008 when the agent certificate was removed before it attached") {
    val opened = openOne()
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe true
    opened.sessions.closeDataChannels(code = 1008, reason              = "the agent certificate was removed")
    val late                 = FakeData()
    val started              = System.nanoTime()
    opened.sessions.attach(sessionId       = opened.sessionId, channel = late)
    (System.nanoTime() - started < 5_000_000_000L) shouldBe true
    late.nextHeard() shouldBe "close 1008 the agent certificate was removed"
  }

  test("a paired session passes frames both ways unchanged and ignores a late failure") {
    val opened = openOne()
    val data   = pair(opened = opened)
    opened.upstream.send(frame = "to OBS")
    data.nextHeard() shouldBe "send to OBS"
    opened.sessions.fromAgent(sessionId = opened.sessionId, frame = "from OBS")
    opened.session.nextHeard() shouldBe "deliver from OBS"
    opened.sessions.sessionFailed(sessionId = opened.sessionId, reason = SessionFailure.Internal)
    opened.session.heard.isEmpty shouldBe true
    opened.control.sent.isEmpty shouldBe true
  }

  test("a client that leaves closes the paired data channel") {
    val opened = openOne()
    val data   = pair(opened = opened)
    opened.upstream.close()
    data.nextHeard() shouldBe "close 1000 the client left"
    opened.upstream.close()
    opened.control.sent.isEmpty shouldBe true
  }

  test("a client that leaves while its session opens cancels it at the agent") {
    val opened = openOne()
    opened.upstream.close()
    opened.control.nextSent() shouldBe RelayMessage.CancelSession(sessionId = opened.sessionId)
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe false
  }

  /** `ready` blocks until released, so `SessionEnded` can arrive while the handshake is still opening. */
  final private class GatedSession extends ClientSession:
    private val entered                    = CountDownLatch(1)
    private val release                    = CountDownLatch(1)
    val heard: LinkedBlockingQueue[String] = LinkedBlockingQueue()

    def ready(negotiatedRpcVersion: Int): Unit =
      entered.countDown()
      if !release.await(TimeoutMillis, TimeUnit.MILLISECONDS) then
        throw AssertionError("the ready gate was not released")
      heard.put(s"ready $negotiatedRpcVersion")

    def failed(): Unit = heard.put("failed")

    def deliver(frame: String): Unit = heard.put(s"deliver $frame")

    def upstreamClosed(code: Int, reason: String): Unit = heard.put(s"closed $code $reason")

    def awaitReady(): Unit =
      if !entered.await(TimeoutMillis, TimeUnit.MILLISECONDS) then throw AssertionError("ready did not start")

    def releaseReady(): Unit = release.countDown()

    def nextHeard(): String = next(queue = heard, what = "session event")

  test("SessionEnded before the client is told ready still closes it with OBS's code") {
    val sessions  = newSessions(yaml = ExampleYaml)
    val control   = FakeControl()
    sessions.greeted(channel = control)
    val session   = GatedSession()
    val _         = sessions.open(client = client, session = session)
    val sessionId = control.nextSent() match
      case RelayMessage.OpenSession(id, _, _) => id
      case other                              => throw AssertionError(s"expected OpenSession, got $other")
    val data = FakeData()
    sessions.claim(sessionId = sessionId) shouldBe true
    sessions.attach(sessionId       = sessionId, channel              = data)
    sessions.sessionReady(sessionId = sessionId, negotiatedRpcVersion = 1)
    session.awaitReady()
    sessions.sessionEnded(sessionId = sessionId, code = Some(4008), reason = "already identified")
    session.heard.isEmpty shouldBe true
    session.releaseReady()
    session.nextHeard() shouldBe "ready 1"
    session.nextHeard() shouldBe "closed 4008 already identified"
    sessions.dataClosed(sessionId = sessionId, code = 1001, reason = "going away")
    session.heard.isEmpty shouldBe true
  }

  test("a data close before SessionReady still closes the client with 4008") {
    val opened = openOne()
    val data   = FakeData()
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe true
    opened.sessions.attach(sessionId       = opened.sessionId, channel = data)
    opened.sessions.dataClosed(sessionId   = opened.sessionId, code    = 1001, reason       = "going away")
    opened.sessions.sessionEnded(sessionId = opened.sessionId, code    = Some(4008), reason = "already identified")
    opened.session.heard.isEmpty shouldBe true
    opened.sessions.sessionReady(sessionId = opened.sessionId, negotiatedRpcVersion = 1)
    opened.session.nextHeard() shouldBe "ready 1"
    opened.session.nextHeard() shouldBe "closed 4008 already identified"
  }

  test("a data close while the session is only claimed still closes the client with 4008") {
    val opened = openOne()
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe true
    opened.sessions.dataClosed(sessionId   = opened.sessionId, code = 1001, reason       = "going away")
    opened.sessions.sessionEnded(sessionId = opened.sessionId, code = Some(4008), reason = "already identified")
    opened.session.heard.isEmpty shouldBe true
    opened.sessions.sessionReady(sessionId = opened.sessionId, negotiatedRpcVersion = 1)
    opened.session.nextHeard() shouldBe "ready 1"
    opened.session.nextHeard() shouldBe "closed 4008 already identified"
  }

  test("a data close before SessionReady, with no SessionEnded, closes the client with 1012") {
    val opened = openOne()
    val data   = FakeData()
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe true
    opened.sessions.attach(sessionId     = opened.sessionId, channel = data)
    opened.sessions.dataClosed(sessionId = opened.sessionId, code    = 4012, reason = "OBS closed")
    opened.session.heard.isEmpty shouldBe true
    opened.sessions.sessionReady(sessionId = opened.sessionId, negotiatedRpcVersion = 1)
    opened.session.nextHeard() shouldBe "ready 1"
    opened.session.nextHeard() shouldBe "closed 1012 the OBS connection was lost"
  }

  test("a close the relay starts before SessionReady tells the client 1011") {
    val opened = openOne()
    val data   = FakeData()
    opened.sessions.claim(sessionId = opened.sessionId) shouldBe true
    opened.sessions.attach(sessionId         = opened.sessionId, channel = data)
    opened.sessions.closingLocally(sessionId = opened.sessionId)
    opened.sessions.dataClosed(
      sessionId = opened.sessionId,
      code      = 1003,
      reason    = "the data channel carries text only",
    )
    opened.session.nextHeard() shouldBe "closed 1011 the session failed"
  }

  test("SessionEnded tells the client OBS's close code, and a later data close changes nothing") {
    val opened = openOne()
    val _      = pair(opened = opened)
    opened.sessions.sessionEnded(sessionId = opened.sessionId, code = Some(4008), reason = "already identified")
    opened.session.nextHeard() shouldBe "closed 4008 already identified"
    opened.sessions.dataClosed(sessionId = opened.sessionId, code = 1001, reason = "going away")
    opened.session.heard.isEmpty shouldBe true
  }

  test("SessionEnded after the data channel closed still tells the client OBS's code") {
    val opened         = openOne()
    val _              = pair(opened = opened)
    opened.sessions.dataClosed(sessionId   = opened.sessionId, code = 1001, reason       = "going away")
    opened.sessions.sessionEnded(sessionId = opened.sessionId, code = Some(4008), reason = "already identified")
    opened.session.nextHeard() shouldBe "closed 4008 already identified"
  }

  test("SessionEnded without a code tells the client 1012") {
    val opened = openOne()
    val _      = pair(opened = opened)
    opened.sessions.sessionEnded(sessionId = opened.sessionId, code = None, reason = "")
    opened.session.nextHeard() shouldBe "closed 1012 the OBS connection was lost"
  }

  test("a data channel that closes without SessionEnded tells the client 1012, and frames for it are dropped after") {
    val opened = openOne()
    val data   = pair(opened = opened)
    opened.sessions.dataClosed(sessionId = opened.sessionId, code = 4012, reason = "OBS closed")
    opened.session.nextHeard() shouldBe "closed 1012 the OBS connection was lost"
    opened.upstream.send(frame = "too late")
    data.heard.isEmpty shouldBe true
  }

  test("a close the relay starts on the data channel tells the client 1011") {
    val opened = openOne()
    val _      = pair(opened = opened)
    opened.sessions.closingLocally(sessionId = opened.sessionId)
    opened.sessions.dataClosed(sessionId = opened.sessionId, code = 1003, reason = "the data channel carries text only")
    opened.session.nextHeard() shouldBe "closed 1011 the session failed"
  }

  test("a paired session is logged by its id, and a password frame is only a byte count") {
    val (opened, lines) = captured {
      val opened          = openOne()
      val _               = pair(opened = opened)
      opened.upstream.send(frame          = Password)
      opened.sessions.fromAgent(sessionId = opened.sessionId, frame = Password)
      opened.upstream.close()
      opened
    }
    val id         = opened.sessionId.text
    val structured = lines.filter(_.startsWith("session="))
    val bytes      = Password.getBytes(StandardCharsets.UTF_8).length.toLong * 2
    structured.exists(line => line.contains(s"session=$id") && line.contains("event=opened")) shouldBe true
    structured.exists { line =>
      line.contains(s"session=$id") && line.contains("event=ended") && line.contains("frames=2") &&
      line.contains(s"bytes=$bytes")
    } shouldBe true
    lines.mkString shouldNotContain Password
  }
