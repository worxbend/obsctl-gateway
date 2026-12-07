package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.protocol.tunnel.RelayMessage
import com.worxbend.obsctl.relay.RelayConfigFixture.{digest, fingerprint, load, AgentText, LaptopText, LoopbackYaml}
import com.worxbend.obsctl.relay.RecordingOpener
import com.worxbend.obsctl.relay.domain.{
  CallerRole,
  ClientConnection,
  ClientOrigin,
  ClientSession,
  ConfigurationRevision,
  ControlChannel,
  DataChannel,
  IdentifiedClient,
  ObsVersions,
  PlainDoor,
}
import java.security.SecureRandom
import java.time.{Clock, Duration}
import wvlet.uni.test.*

/** An upgrade can be admitted while a fingerprint is still trusted, and open only after the revocation pass has
  * finished. The watcher then stores the file hash, so nothing scans that socket again (SPEC 4.2 rule 8).
  */
class LateAdmissionReloadTest extends UniTest:
  private val ReloadNanos = 5_000_000_000L
  private val PhoneText   = digest(start = "c0de")
  private val OtherAgent  = digest(start = "ab12")
  private val Versions    = ObsVersions(
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = "5.5.4",
    rpcVersion          = 1,
  )

  final private case class Closed(code: Int, reason: String)

  final private class NotedConnection extends ClientConnection:
    var sent: Vector[String]       = Vector.empty
    var heardClose: Option[Closed] = None

    def send(frame: String): Unit = sent = sent :+ frame

    def close(code: Int, reason: String): Unit = heardClose = Some(Closed(code = code, reason = reason))

    def identified(): Unit = ()

  final private class NotedChannel extends ControlChannel:
    var heardClose: Option[Closed] = None
    var sent: Vector[RelayMessage] = Vector.empty

    def send(message: RelayMessage): Unit = sent = sent :+ message

    def close(code: Int, reason: String): Unit = heardClose = Some(Closed(code = code, reason = reason))

  final private class NotedData extends DataChannel:
    var heardClose: Option[Closed] = None

    def send(frame: String): Unit = ()

    def close(code: Int, reason: String): Unit = heardClose = Some(Closed(code = code, reason = reason))

  final private class QuietSession extends ClientSession:
    def ready(negotiatedRpcVersion: Int): Unit = ()

    def failed(): Unit = ()

    def deliver(frame: String): Unit = ()

    def upstreamClosed(code: Int, reason: String): Unit = ()

  final private class IdleDoor extends PlainDoor:
    def stopPlain(): Unit = ()

    def startPlain(): Unit = ()

  final private case class World(
    slot:       ActiveRelayConfig,
    changes:    ConfigurationChanges,
    handshakes: ClientHandshakes,
    sessions:   AgentSessions,
    control:    AgentControl,
    revision:   ConfigurationRevision,
  )

  /** The running snapshot still trusts the laptop and the agent. `revision` removes both. */
  private def admitted(): World =
    val previous   = load(yaml = LoopbackYaml)
    val proposed   = load(yaml = LoopbackYaml.replace(LaptopText, PhoneText).replace(AgentText, OtherAgent))
    val slot       = ActiveRelayConfig(initial = previous)
    val sessionLog = SessionLog(interval = Duration.ofHours(1), clock = Clock.systemUTC())
    val sessions   = AgentSessions(configuration = slot, random = SecureRandom(), sessionLog = sessionLog)
    val handshakes = ClientHandshakes(
      configuration = slot,
      opener        = RecordingOpener(),
      random        = SecureRandom(),
      lockout       = ClientLockout(),
      sessionLog    = sessionLog,
    )
    val control = AgentControl(configuration = slot, events = sessions, clients = handshakes)
    World(
      slot    = slot,
      changes = ConfigurationChanges(
        slot     = slot,
        door     = IdleDoor(),
        control  = control,
        sessions = sessions,
        clients  = handshakes,
      ),
      handshakes = handshakes,
      sessions   = sessions,
      control    = control,
      revision   = ConfigurationRevision.between(
        previous = previous,
        proposed = proposed,
        password = previous.password,
      ),
    )

  private def within(deadlineNanos: Long): Unit = (System.nanoTime() < deadlineNanos) shouldBe true

  test("a client admitted before the reload closes with 4011 when onOpen runs after the revocation pass") {
    val world = admitted()
    world.slot.current.trust.roleOf(fingerprint = fingerprint(text = LaptopText)) shouldBe
      Some(CallerRole.Client(name = "laptop"))
    val deadline = System.nanoTime() + ReloadNanos
    world.changes.apply(revision = world.revision)
    val removed  = NotedConnection()
    val _        = world.handshakes.begin(
      versions   = Versions,
      connection = removed,
      caller     = "127.0.0.1",
      origin     = ClientOrigin.Tls(fingerprint = fingerprint(text = LaptopText)),
    )
    within(deadlineNanos = deadline)
    removed.heardClose shouldBe Some(Closed(code = 4011, reason = "certificate removed"))
    removed.sent shouldBe Vector.empty
    val kept = NotedConnection()
    val _    = world.handshakes.begin(
      versions   = Versions,
      connection = kept,
      caller     = "127.0.0.1",
      origin     = ClientOrigin.Tls(fingerprint = fingerprint(text = PhoneText)),
    )
    kept.heardClose shouldBe None
    kept.sent.nonEmpty shouldBe true
    val plain = NotedConnection()
    val _     = world.handshakes.begin(
      versions   = Versions,
      connection = plain,
      caller     = "127.0.0.1",
      origin     = ClientOrigin.Plain,
    )
    plain.heardClose shouldBe None
  }

  test("an agent channel admitted before the reload closes with 1008 when onOpen runs after the revocation pass") {
    val world = admitted()
    world.slot.current.trust.roleOf(fingerprint = fingerprint(text = AgentText)) shouldBe Some(CallerRole.Agent)
    val deadline = System.nanoTime() + ReloadNanos
    world.changes.apply(revision = world.revision)
    val removed  = NotedChannel()
    world.control.opened(channel = removed, fingerprint = Some(fingerprint(text = AgentText)))
    within(deadlineNanos         = deadline)
    removed.heardClose shouldBe Some(Closed(code = 1008, reason = "the agent certificate was removed"))
    val client = NotedConnection()
    val _      = world.handshakes.begin(
      versions   = Versions,
      connection = client,
      caller     = "127.0.0.1",
      origin     = ClientOrigin.Tls(fingerprint = fingerprint(text = PhoneText)),
    )
    world.control.closed(channel = removed)
    client.heardClose shouldBe None
    val kept = NotedChannel()
    world.control.opened(channel = kept, fingerprint = Some(fingerprint(text = OtherAgent)))
    kept.heardClose shouldBe None
    val direct = NotedChannel()
    world.control.opened(channel = direct)
    direct.heardClose shouldBe None
  }

  test(
    "a late onOpen before the trust scan does not replace the held channel and closes its data channels with 1008 and client sessions with 1012"
  ) {
    val world   = admitted()
    val agent   = fingerprint(text = AgentText)
    val held    = NotedChannel()
    world.control.opened(channel   = held, fingerprint = Some(agent))
    world.sessions.greeted(channel = held)
    val _       = world.sessions.open(
      client  = IdentifiedClient(rpcVersion = 1, eventSubscriptions = None),
      session = QuietSession(),
    )
    val sessionId = openedSession(channel = held)
    world.sessions.claim(sessionId = sessionId) shouldBe true
    val data                    = NotedData()
    world.sessions.attach(sessionId       = sessionId, channel              = data)
    world.sessions.sessionReady(sessionId = sessionId, negotiatedRpcVersion = 1)
    val client                  = NotedConnection()
    val _                       = world.handshakes.begin(
      versions   = Versions,
      connection = client,
      caller     = "127.0.0.1",
      origin     = ClientOrigin.Plain,
    )
    val deadline    = System.nanoTime() + ReloadNanos
    world.slot.replace(config    = world.revision.applied)
    val late        = NotedChannel()
    world.control.opened(channel = late, fingerprint = Some(agent))
    world.changes.apply(revision = world.revision)
    within(deadlineNanos         = deadline)
    late.heardClose shouldBe Some(Closed(code = 1008, reason = "the agent certificate was removed"))
    held.heardClose shouldBe Some(Closed(code = 1008, reason = "the agent certificate was removed"))
    data.heardClose shouldBe Some(Closed(code = 1008, reason = "the agent certificate was removed"))
    client.heardClose shouldBe Some(Closed(code = 1012, reason = "the agent certificate was removed"))
  }

  private def openedSession(channel: NotedChannel) = channel.sent.collectFirst {
    case RelayMessage.OpenSession(sessionId, _, _) => sessionId
  }.getOrElse(throw AssertionError("the held channel was not sent OpenSession"))
