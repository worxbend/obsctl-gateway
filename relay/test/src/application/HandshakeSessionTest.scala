package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{
  AuthenticationParameters,
  Challenge,
  HandshakeCodec,
  Identified,
  ObsAuthentication,
  PasswordVerifier,
  Salt,
}
import com.worxbend.obsctl.relay.RecordingOpener
import com.worxbend.obsctl.relay.RelayConfigFixture.Password
import com.worxbend.obsctl.relay.domain.{
  ClientConnection,
  ClientHandshake,
  ClientSession,
  IdentifiedClient,
  ObsVersions,
  SessionOpener,
  UpstreamSession,
}
import java.security.SecureRandom
import java.time.{Clock, Duration}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.{Handler, Level, Logger, LogRecord}
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*
import wvlet.uni.test.*

class HandshakeSessionTest extends UniTest:
  final private case class Closed(code: Int, reason: String)

  final private class FakeConnection extends ClientConnection:
    val sent: ArrayBuffer[String]   = ArrayBuffer.empty
    val closes: ArrayBuffer[Closed] = ArrayBuffer.empty

    def send(frame: String): Unit = sent += frame

    def close(code: Int, reason: String): Unit = closes += Closed(code = code, reason = reason)

    def identified(): Unit = ()

  private val random    = SecureRandom()
  private val password  = PasswordVerifier(password = Sensitive(Password), salt = Salt.random(random = random))
  private val challenge = Challenge.random(random = random)
  private val versions  = ObsVersions(obsStudioVersion = None, obsWebSocketVersion = "5.5.4", rpcVersion = 1)

  private def authenticationString: String =
    ObsAuthentication.respond(
      password   = Sensitive(Password),
      parameters = AuthenticationParameters(challenge = challenge, salt = password.salt),
    )

  private val goodIdentify =
    s"""{"op":1,"d":{"rpcVersion":1,"authentication":"$authenticationString","eventSubscriptions":33}}"""

  private val identified = HandshakeCodec.encodeIdentified(identified = Identified(negotiatedRpcVersion = 1))

  /** Fails the session before `open` returns, as when the agent answers at once, and hands out an upstream anyway. */
  final private class FailingOpener extends SessionOpener:
    val upstream: RecordingOpener.RecordingUpstream = RecordingOpener.RecordingUpstream()

    def open(client: IdentifiedClient, session: ClientSession): UpstreamSession =
      session.failed()
      upstream

  private def begin(connection: ClientConnection, opener: SessionOpener): HandshakeSession =
    HandshakeSession.begin(
      start              = ClientHandshake.start(versions = versions, password = password, challenge = challenge),
      connection         = connection,
      opener             = opener,
      caller             = "192.0.2.7",
      identifyTimeout    = Duration.ofMinutes(5),
      outboundLimitBytes = 1_000_000,
      sessionLog         = SessionLog(interval = Duration.ofHours(1), clock = Clock.systemUTC()),
    )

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

  test("Hello goes out when the session begins") {
    val connection = FakeConnection()
    val _          = begin(connection = connection, opener = RecordingOpener())
    connection.sent.toSeq.map(frame => HandshakeCodec.decodeHello(text = frame).map(_.rpcVersion)) shouldBe
      Seq(Right(1))
  }

  test("a correct Identify opens the upstream; readiness sends Identified, then client frames go upstream") {
    val connection = FakeConnection()
    val opener     = RecordingOpener()
    val session    = begin(connection = connection, opener = opener)
    session.received(frame = goodIdentify)
    val opened     = opener.nextOpened()
    opened.client shouldBe IdentifiedClient(rpcVersion = 1, eventSubscriptions = Some(33L))
    connection.sent.size shouldBe 1
    opened.session.ready(negotiatedRpcVersion = 1)
    connection.sent.last shouldBe HandshakeCodec.encodeIdentified(identified = Identified(negotiatedRpcVersion = 1))
    session.received(frame = """{"op":6,"d":{"requestType":"GetVersion","requestId":"a"}}""")
    opened.upstream.nextFrame() shouldBe """{"op":6,"d":{"requestType":"GetVersion","requestId":"a"}}"""
  }

  test("a wrong password closes the client with 4009 and opens nothing") {
    val connection = FakeConnection()
    val opener     = RecordingOpener()
    begin(connection = connection, opener = opener)
      .received(frame = """{"op":1,"d":{"rpcVersion":1,"authentication":"not the response"}}""")
    connection.closes.toSeq shouldBe Seq(Closed(code = 4009, reason = "authentication failed"))
    opener.hasOpened shouldBe false
  }

  test("a wrong password is logged as AuthenticationFailed for the caller, and the password stays out") {
    val connection = FakeConnection()
    val lines      = logged {
      begin(connection = connection, opener = RecordingOpener())
        .received(frame = """{"op":1,"d":{"rpcVersion":1,"authentication":"not the response"}}""")
    }
    connection.closes.toSeq shouldBe Seq(Closed(code = 4009, reason = "authentication failed"))
    lines.exists { line =>
      line.startsWith("session=- ") && line.contains("reason=AuthenticationFailed") &&
      line.contains("caller=192.0.2.7")
    } shouldBe true
    val text = lines.mkString
    text shouldNotContain Password
    text shouldNotContain authenticationString
  }

  test("an OpenFailed after the session is opened is refused with that session id and the caller") {
    val connection = FakeConnection()
    val opener     = RecordingOpener()
    val seen       = ConcurrentLinkedQueue[String]()
    val lines      = logged {
      val session = begin(connection = connection, opener = opener)
      session.received(frame = goodIdentify)
      val opened  = opener.nextOpened()
      seen.add(opened.upstream.sessionId.text): Unit
      opened.session.failed()
    }
    val sessionId = Option(seen.poll()).getOrElse(throw AssertionError("no session was opened"))
    openedRefusal(lines = lines, sessionId = sessionId, reason = "SessionUnavailable")
  }

  test("a client text frame while opening is refused with that session id and the caller") {
    val connection = FakeConnection()
    val opener     = RecordingOpener()
    val lines      = logged {
      val session = begin(connection = connection, opener = opener)
      session.received(frame = goodIdentify)
      session.received(frame = """{"op":6,"d":{"requestType":"GetVersion","requestId":"a"}}""")
    }
    openedRefusal(lines = lines, sessionId = opener.nextOpened().upstream.sessionId.text, reason = "Undecodable")
  }

  test("a binary frame while opening is refused with that session id and the caller") {
    val connection = FakeConnection()
    val opener     = RecordingOpener()
    val lines      = logged {
      val session = begin(connection = connection, opener = opener)
      session.received(frame = goodIdentify)
      session.receivedBinary()
    }
    openedRefusal(lines = lines, sessionId = opener.nextOpened().upstream.sessionId.text, reason = "Undecodable")
  }

  test("an identified session log contains neither the password nor the authentication string") {
    val authentication = ObsAuthentication.respond(
      password   = Sensitive(Password),
      parameters = AuthenticationParameters(challenge = challenge, salt = password.salt),
    )
    val connection = FakeConnection()
    val opener     = RecordingOpener()
    val lines      = logged {
      val session                                 = begin(connection = connection, opener = opener)
      session.received(frame                                 = goodIdentify)
      opener.nextOpened().session.ready(negotiatedRpcVersion = 1)
      session.received(frame                                 = Password)
    }
    val text = lines.mkString
    text shouldNotContain Password
    text shouldNotContain authentication
  }

  test("a failed upstream closes the client with 1011") {
    val connection = FakeConnection()
    val opener     = RecordingOpener()
    begin(connection = connection, opener = opener).received(frame = goodIdentify)
    opener.nextOpened().session.failed()
    connection.closes.toSeq shouldBe Seq(Closed(code = 1011, reason = "the OBS session could not be opened"))
  }

  test("a client that leaves while its upstream is opening ends the upstream") {
    val opener  = RecordingOpener()
    val session = begin(connection = FakeConnection(), opener = opener)
    session.received(frame = goodIdentify)
    session.disconnected()
    opener.nextOpened().upstream.isClosed shouldBe true
  }

  test("readiness sends Identified, then the OBS frames held while opening in order; later ones pass straight on") {
    val connection       = FakeConnection()
    val opener           = RecordingOpener()
    val session          = begin(connection = connection, opener = opener)
    session.received(frame       = goodIdentify)
    val opened           = opener.nextOpened()
    opened.session.deliver(frame = "first")
    opened.session.deliver(frame = "second")
    connection.sent.size shouldBe 1
    opened.session.ready(negotiatedRpcVersion = 1)
    opened.session.deliver(frame              = "third")
    connection.sent.toSeq.drop(1) shouldBe Seq(identified, "first", "second", "third")
  }

  test("an upstream that finishes opening after its session closed is closed, not leaked") {
    val opener     = FailingOpener()
    val connection = FakeConnection()
    begin(connection = connection, opener = opener).received(frame = goodIdentify)
    connection.closes.map(_.code).toSeq shouldBe Seq(1011)
    opener.upstream.isClosed shouldBe true
  }

  test("an upstream that closes after Identified closes the client with its code") {
    val connection = FakeConnection()
    val opener     = RecordingOpener()
    begin(connection = connection, opener = opener).received(frame = goodIdentify)
    val opened     = opener.nextOpened()
    opened.session.ready(negotiatedRpcVersion                      = 1)
    opened.session.upstreamClosed(code                             = 4012, reason = "OBS closed")
    connection.closes.toSeq shouldBe Seq(Closed(code = 4012, reason = "OBS closed"))
  }

  test("a second Identify before Identified closes the client with 4008 and ends the upstream") {
    val connection = FakeConnection()
    val opener     = RecordingOpener()
    val session    = begin(connection = connection, opener = opener)
    session.received(frame = goodIdentify)
    session.received(frame = goodIdentify)
    connection.closes.map(_.code).toSeq shouldBe Seq(4008)
    opener.nextOpened().upstream.isClosed shouldBe true
  }

  /** One refusal after `open` has returned: the upstream's own id, and the caller, on that line. */
  private def openedRefusal(lines: Vector[String], sessionId: String, reason: String): Unit =
    lines.filter(_.contains("event=refused")) match
      case Vector(refusal) =>
        refusal shouldContain s"session=$sessionId"
        refusal shouldContain s"reason=$reason"
        refusal shouldContain "caller=192.0.2.7"
      case found => throw AssertionError(s"expected one refusal, got ${found.size}")
    val text = lines.mkString
    text shouldNotContain Password
    text shouldNotContain authenticationString
