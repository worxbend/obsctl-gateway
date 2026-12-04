package com.worxbend.obsctl.agent.application

import com.worxbend.obsctl.agent.{SharedWebSocketClient, TestCertificates, TlsDoor}
import com.worxbend.obsctl.agent.adapter.{FileRelayPins, TlsGatewayDialer, TrustFile}
import com.worxbend.obsctl.agent.domain.{
  AgentConfig,
  AgentIdentity,
  GatewayDialer,
  GatewayEndpoint,
  GatewayFrameSink,
  GatewayLink,
  GatewayUnreachable,
  ObsEndpoint,
}
import com.worxbend.obsctl.kernel.{CertificateFingerprint, PemCertificate, Sensitive}
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, Limits, RelayMessage, TunnelProtocol}
import java.net.ServerSocket
import java.nio.file.{Files, Path}
import java.util.Comparator
import scala.annotation.tailrec
import scala.util.Using
import wvlet.uni.test.*

/** The agent's TLS door: pin the relay, present the identity, and keep `trust.yml` (SPEC 4.3 rule 6, SPEC 4.5). */
class AgentTrustTest extends UniTest:
  private val limits =
    Limits(pingIntervalMs = 60000, sessionOpenTimeoutMs = 2000, maxMessageBytes = 4194304)

  private val FollowBudgetNanos = 5_000_000_000L

  test(
    "against a local TLS server the agent connects only when the server certificate is pinned and presents its identity"
  ) {
    val relayPin = certificate(name = "relay")
    val agentPin = certificate(name = "agent")
    val accepted = Files.createTempDirectory("agent-trust-ok")
    val refused  = Files.createTempDirectory("agent-trust-no")
    try
      withDoor(server = "relay", directory = accepted, seed = Set(relayPin)) { fixture =>
        val opened = dial(dialer = fixture.dialer)
        opened.isRight shouldBe true
        opened.foreach(_.close(code = 1000, reason = "test"))
        fixture.door.clientFingerprint shouldBe agentPin
      }
      withDoor(server = "stranger", directory = refused, seed = Set(relayPin)) { fixture =>
        dial(dialer = fixture.dialer).isLeft shouldBe true
      }
    finally
      deleteTree(accepted)
      deleteTree(refused)
  }

  test("a valid TrustUpdate is stored, acknowledged and survives a restart") {
    val relayPin  = certificate(name = "relay")
    val updated   = Set(relayPin, certificate(name = "stranger"))
    val directory = Files.createTempDirectory("agent-trust-update")
    try
      withDoor(server = "relay", directory = directory, seed = Set(relayPin)) { fixture =>
        greet(fixture = fixture, certificates = Set(relayPin)) shouldBe
          AgentMessage.TrustAck(gatewayCertificates = Set(relayPin))
        fixture.relay.send(message = RelayMessage.TrustUpdate(gatewayCertificates = updated))
        fixture.relay.nextMessage() shouldBe AgentMessage.TrustAck(gatewayCertificates = updated)
      }
      reopened(directory = directory, seed = Set(relayPin)) shouldBe updated
    finally deleteTree(directory)
  }

  test("an empty TrustUpdate is refused and acknowledged with the old set") {
    val relayPin  = certificate(name = "relay")
    val oldSet    = Set(relayPin)
    val directory = Files.createTempDirectory("agent-trust-empty")
    try
      withDoor(server = "relay", directory = directory, seed = oldSet) { fixture =>
        greet(fixture = fixture, certificates = oldSet) shouldBe AgentMessage.TrustAck(gatewayCertificates = oldSet)
        fixture.relay.send(message = RelayMessage.TrustUpdate(gatewayCertificates = Set.empty))
        fixture.relay.nextMessage() shouldBe AgentMessage.TrustAck(gatewayCertificates = oldSet)
      }
      reopened(directory = directory, seed = oldSet) shouldBe oldSet
    finally deleteTree(directory)
  }

  test("a TrustUpdate without the connection certificate is refused and acknowledged with the old set") {
    val relayPin  = certificate(name = "relay")
    val oldSet    = Set(relayPin)
    val directory = Files.createTempDirectory("agent-trust-missing")
    try
      withDoor(server = "relay", directory = directory, seed = oldSet) { fixture =>
        greet(fixture = fixture, certificates = oldSet) shouldBe AgentMessage.TrustAck(gatewayCertificates = oldSet)
        fixture.relay.send(message =
          RelayMessage.TrustUpdate(gatewayCertificates = Set(certificate(name = "stranger")))
        )
        fixture.relay.nextMessage() shouldBe AgentMessage.TrustAck(gatewayCertificates = oldSet)
      }
      reopened(directory = directory, seed = oldSet) shouldBe oldSet
    finally deleteTree(directory)
  }

  test("a running agent follows a changed trust.yml within 5 s") {
    val relayPin  = certificate(name = "relay")
    val stranger  = certificate(name = "stranger")
    val directory = Files.createTempDirectory("agent-trust-watch")
    try
      withDoor(server = "stranger", directory = directory, seed = Set(relayPin)) { fixture =>
        dial(dialer = fixture.dialer).isLeft shouldBe true
        TrustFile.write(file = TrustFile.location(directory), pins = Set(stranger)).isRight shouldBe true
        connectedWithin(dialer = fixture.dialer, deadlineNanos = System.nanoTime() + FollowBudgetNanos) shouldBe true
      }
    finally deleteTree(directory)
  }

  final private case class Fixture(
    relay:   com.worxbend.obsctl.agent.ScriptedRelay,
    door:    TlsDoor,
    dialer:  TlsGatewayDialer,
    control: RelayControl,
  )

  private def withDoor[A](server: String, directory: Path, seed: Set[CertificateFingerprint])(body: Fixture => A): A =
    val relay = com.worxbend.obsctl.agent.ScriptedRelay.start()
    val door  = TlsDoor.start(identityFile = TestCertificates.file(s"$server.p12"), relayPort = relay.port)
    try
      val config = agentConfig(directory = directory, port = door.port, certificates = seed)
      TlsGatewayDialer.open(config = config) match
        case Left(error)   => fail(error.message)
        case Right(dialer) =>
          com.worxbend.obsctl.agent.AgentDesign
            .of(config = config, gateway = dialer)
            .run { (control: RelayControl) =>
              SharedWebSocketClient.forget()
              body(Fixture(relay = relay, door = door, dialer = dialer, control = control))
            }
    finally
      door.close()
      relay.close()

  private def agentConfig(directory: Path, port: Int, certificates: Set[CertificateFingerprint]): AgentConfig =
    val obsPort = Using.resource(new ServerSocket(0))(_.getLocalPort)
    AgentConfig(
      gateway   = GatewayEndpoint(host = "127.0.0.1", port = port, certificates = certificates),
      identity  = AgentIdentity(file = TestCertificates.file("agent.p12"), password = Sensitive("spike")),
      obs       = ObsEndpoint(url = s"ws://127.0.0.1:$obsPort", password = Sensitive("local-obs-password")),
      directory = directory,
    )

  private def greet(fixture: Fixture, certificates: Set[CertificateFingerprint]): AgentMessage =
    fixture.control.connect().fold(unreachable => fail(unreachable.detail), _ => ()): Unit
    fixture.relay.nextMessage() shouldMatch { case _: AgentMessage.AgentHello => }
    fixture.relay.send(message = RelayMessage.Welcome(limits = limits, gatewayCertificates = certificates))
    fixture.relay.nextMessage()

  private def dial(dialer: GatewayDialer): Either[GatewayUnreachable, GatewayLink] =
    dialer.dial(route = TunnelProtocol.Routes.Control, headers = Map.empty, sink = Quiet)

  @tailrec
  private def connectedWithin(dialer: GatewayDialer, deadlineNanos: Long): Boolean =
    if System.nanoTime() > deadlineNanos then false
    else
      dial(dialer) match
        case Right(link) =>
          link.close(code = 1000, reason = "test")
          true
        case Left(_) =>
          Thread.sleep(200)
          connectedWithin(dialer = dialer, deadlineNanos = deadlineNanos)

  private def reopened(directory: Path, seed: Set[CertificateFingerprint]): Set[CertificateFingerprint] =
    FileRelayPins.open(directory = directory, seed = seed).fold(error => fail(error.message), _.current)

  private def certificate(name: String): CertificateFingerprint =
    PemCertificate
      .read(file = TestCertificates.file(s"$name.crt"))
      .fold(error => fail(error.message), _.fingerprint)

  private def deleteTree(directory: Path): Unit =
    if Files.exists(directory) then
      Using.resource(Files.walk(directory)) { paths =>
        paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path): Unit)
      }

  private object Quiet extends GatewayFrameSink:
    def received(link: GatewayLink, frame: String): Unit = ()

    def receivedBinary(link: GatewayLink): Unit = ()

    def closed(link: GatewayLink, code: Int, reason: String): Unit = ()
