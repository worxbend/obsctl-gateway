package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, Hello}
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, ObsStatus, TunnelProtocol}
import com.worxbend.obsctl.relay.RelayConfigFixture.{load, AgentText, LaptopText, LoopbackYaml}
import com.worxbend.obsctl.relay.domain.{AgentPresence, AgentStatus, SessionOpener}
import com.worxbend.obsctl.relay.{RecordingOpener, RelayDesign}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.{Handler, Level, Logger, LogRecord}
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import scala.util.Using
import wvlet.uni.design.Design
import wvlet.uni.test.*

/** Lockout and the address allow-list on the client door, with real loopback sockets (SPEC 4.2 rule 2, 4.4, 5, S7). */
class AbuseControlsTest extends UniTest:
  private val Client     = TunnelProtocol.Routes.Client
  private val Control    = TunnelProtocol.Routes.Control
  private val Data       = TunnelProtocol.Routes.Data
  private val Addr       = TunnelProtocol.Headers.ClientAddr
  private val ClientCert = TunnelProtocol.Headers.ClientCert

  private val ShortLockout = "lockout: { failures: 5, window_s: 30, duration_s: 30 }"
  private val FastLockout  = "lockout: { failures: 2, window_s: 30, duration_s: 30 }"

  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )

  final private case class Relay(plainPort: Int, tlsPort: Int, presence: AgentPresence)

  private def yaml(allowedAddresses: String, lockout: String): String =
    LoopbackYaml
      .replace("allowed_addresses: []", s"allowed_addresses: $allowedAddresses")
      .replace("lockout: { failures: 5, window_s: 60, duration_s: 60 }", lockout)

  private def withRelay[A](config: String)(body: Relay => A): A =
    val opener = RecordingOpener()
    (RelayDesign.of(config = load(yaml = config)) + Design.newDesign.bindInstance[SessionOpener](opener)).withSession {
      session =>
        val ports = session.build[RelayListeners].ports.getOrElse(throw AssertionError("the listeners did not start"))
        body(
          Relay(
            plainPort = ports.plain.getOrElse(throw AssertionError("the plain listener did not start")),
            tlsPort   = ports.tls,
            presence  = session.build[AgentPresence],
          )
        )
    }

  private def withAgent[A](relay: Relay)(body: => A): A =
    val agent = ScriptedAgent.connect(port = relay.tlsPort, certificate = AgentText)
    try
      agent.send(message =
        AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = "0.1.0", obs = obsUp)
      )
      val deadline = System.nanoTime() + 5_000_000_000L
      while relay.presence.status != AgentStatus.Online(obs = obsUp) && System.nanoTime() < deadline do Thread.sleep(10)
      relay.presence.status shouldBe AgentStatus.Online(obs = obsUp)
      body
    finally agent.close()

  private def addr(address: String): Seq[(String, String)] = Seq(Addr -> address)

  private def status(relay: Relay, headers: Seq[(String, String)]): Int =
    RawUpgrade.status(port = relay.plainPort, path = Client, headers = headers)

  private def tlsStatus(relay: Relay, headers: Seq[(String, String)]): Int =
    RawUpgrade.status(port = relay.tlsPort, path = Client, headers = headers)

  private def tlsClient(address: Option[String]): Seq[(String, String)] =
    val certificate = Seq(ClientCert -> LaptopText)
    address.fold(certificate)(value => certificate ++ addr(address = value))

  private def readHello(client: RawClient): Hello =
    HandshakeCodec.decodeHello(text = client.nextText()).fold(error => throw AssertionError(error.toString), identity)

  /** A wrong password, which the relay already closes with 4009. */
  private def failAuthentication(relay: Relay, headers: Seq[(String, String)]): Closed =
    failAuthentication(port = relay.plainPort, headers = headers)

  private def failTlsAuthentication(relay: Relay, headers: Seq[(String, String)]): Closed =
    failAuthentication(port = relay.tlsPort, headers = headers)

  private def failAuthentication(port: Int, headers: Seq[(String, String)]): Closed =
    Using.resource(RawUpgrade.open(port = port, path = Client, headers = headers)) { client =>
      val _ = readHello(client = client)
      client.sendText("""{"op":1,"d":{"rpcVersion":1,"authentication":"wrong"}}""")
      client.awaitClose()
    }

  private def logged[A](body: => A): (A, Vector[String]) =
    val records = ConcurrentLinkedQueue[String]()
    val handler = new Handler:
      setLevel(Level.ALL)
      override def publish(record: LogRecord): Unit = records.add(record.getMessage): Unit
      override def flush(): Unit                    = ()
      override def close(): Unit                    = ()
    val root = Logger.getLogger("")
    root.addHandler(handler)
    try
      val result = body
      (result, records.asScala.toVector)
    finally root.removeHandler(handler)

  test("five closes with 4009 from one address get 429, and another address still upgrades") {
    val locked = "198.51.100.11"
    val other  = "198.51.100.12"
    withRelay(config = yaml(allowedAddresses = "[]", lockout = ShortLockout)) { relay =>
      withAgent(relay = relay) {
        (1 to 5).foreach { _ =>
          failAuthentication(relay = relay, headers = addr(address = locked)) shouldBe
            Closed(code = 4009, reason = "authentication failed")
        }
        status(relay = relay, headers = addr(address = locked)) shouldBe 429
        status(relay = relay, headers = addr(address = other)) shouldBe 101
      }
    }
  }

  test("an address outside a non-empty allow-list gets 403 before the upgrade") {
    val outside = "198.51.100.21"
    withRelay(config = yaml(allowedAddresses = "[ 192.0.2.0/24 ]", lockout = ShortLockout)) { relay =>
      val (code, lines) = logged(status(relay = relay, headers = addr(address = outside)))
      code shouldBe 403
      val aboutCaller = lines.filter(_.contains(outside))
      aboutCaller.nonEmpty shouldBe true
      aboutCaller.exists(_.contains("wrong")) shouldBe false
    }
  }

  test("an address outside the allow-list is one refusal line naming the reason and the caller") {
    val outside = "198.51.100.21"
    withRelay(config = yaml(allowedAddresses = "[ 192.0.2.0/24 ]", lockout = ShortLockout)) { relay =>
      val (code, lines) = logged(status(relay = relay, headers = addr(address = outside)))
      code shouldBe 403
      lines.exists { line =>
        line.startsWith("session=") && !line.contains("\n") && line.contains("event=refused") &&
        line.contains("reason=AddressNotAllowed") && line.contains(s"caller=$outside") &&
        line.contains("refusal.AddressNotAllowed=1")
      } shouldBe true
    }
  }

  test("a caller without the address header gets 403 when the allow-list is not empty") {
    withRelay(config = yaml(allowedAddresses = "[ 192.0.2.0/24 ]", lockout = ShortLockout)) { relay =>
      status(relay = relay, headers = Seq.empty) shouldBe 403
    }
  }

  test("an empty allow-list still allows a missing address header") {
    withRelay(config = LoopbackYaml) { relay =>
      withAgent(relay = relay) {
        status(relay = relay, headers = Seq.empty) shouldBe 101
      }
    }
  }

  test("an address inside a non-empty allow-list is not refused") {
    withRelay(config = yaml(allowedAddresses = "[ 192.0.2.0/24 ]", lockout = ShortLockout)) { relay =>
      withAgent(relay = relay) {
        status(relay = relay, headers = addr(address = "192.0.2.30")) shouldBe 101
      }
    }
  }

  test("five closes with 4009 on the TLS client door return 429, and an agent route on that listener still does not") {
    val locked = "198.51.100.71"
    withRelay(config = yaml(allowedAddresses = "[]", lockout = ShortLockout)) { relay =>
      withAgent(relay = relay) {
        (1 to 5).foreach { _ =>
          failTlsAuthentication(relay = relay, headers = tlsClient(address = Some(locked))) shouldBe
            Closed(code = 4009, reason = "authentication failed")
        }
        tlsStatus(relay = relay, headers = tlsClient(address = Some(locked))) shouldBe 429
      }
      agentStatus(relay = relay, path = Control, address = locked) shouldBe 101
      agentStatus(relay = relay, path = Data, address = locked) shouldBe 400
    }
  }

  test(
    "on the TLS client listener, before the upgrade, an outside address gets 403 and a missing address header gets 403 when the allow-list is not empty"
  ) {
    val outside = "198.51.100.81"
    withRelay(config = yaml(allowedAddresses = "[ 192.0.2.0/24 ]", lockout = ShortLockout)) { relay =>
      tlsStatus(relay = relay, headers = tlsClient(address = Some(outside))) shouldBe 403
      tlsStatus(relay = relay, headers = tlsClient(address = None)) shouldBe 403
    }
  }

  test("neither the allow-list nor lockout refuses an agent route") {
    val outside = "198.51.100.40"
    val locked  = "192.0.2.40"
    val other   = "192.0.2.41"
    withRelay(config = yaml(allowedAddresses = "[ 192.0.2.0/24 ]", lockout = ShortLockout)) { relay =>
      status(relay = relay, headers = addr(address = outside)) shouldBe 403
      // A control upgrade is the agent connecting. One while ScriptedAgent holds the channel replaces that agent.
      agentStatus(relay = relay, path = Control, address = outside) shouldBe 101
      agentStatus(relay = relay, path = Data, address = outside) shouldBe 400
      withAgent(relay = relay) {
        (1 to 5).foreach { _ =>
          failAuthentication(relay = relay, headers = addr(address = locked)) shouldBe
            Closed(code = 4009, reason = "authentication failed")
        }
        status(relay = relay, headers = addr(address = locked)) shouldBe 429
        status(relay = relay, headers = addr(address = other)) shouldBe 101
      }
      agentStatus(relay = relay, path = Control, address = locked) shouldBe 101
      agentStatus(relay = relay, path = Data, address = locked) shouldBe 400
    }
  }

  test("closes other than 4009 do not lock the address") {
    val caller = "198.51.100.50"
    withRelay(config = yaml(allowedAddresses = "[]", lockout = ShortLockout)) { relay =>
      withAgent(relay = relay) {
        (1 to 5).foreach { _ =>
          Using.resource(RawUpgrade.open(port = relay.plainPort, path = Client, headers = addr(address = caller))) {
            client =>
              val _ = readHello(client = client)
              client.sendText("not json")
              client.awaitClose().code shouldBe 4002
          }
        }
        status(relay = relay, headers = addr(address = caller)) shouldBe 101
      }
    }
  }

  test("a locked address gets 429 before the session cap can answer 503") {
    val locked = "198.51.100.61"
    val holder = "198.51.100.62"
    val fresh  = "198.51.100.63"
    val config = yaml(allowedAddresses = "[]", lockout = FastLockout).replace("max_sessions: 16", "max_sessions: 1")
    withRelay(config = config) { relay =>
      withAgent(relay = relay) {
        (1 to 2).foreach { _ =>
          // The close frame can arrive before onClose frees the only session slot. That 503 is the lag, not the cap.
          failWhenAdmitted(relay = relay, headers = addr(address = locked)) shouldBe
            Closed(code = 4009, reason = "authentication failed")
        }
        Using.resource(openWhenAdmitted(relay = relay, headers = addr(address = holder))) { held =>
          held.status shouldBe 101
          status(relay = relay, headers = addr(address = locked)) shouldBe 429
          status(relay = relay, headers = addr(address = fresh)) shouldBe 503
        }
      }
    }
  }

  /** Opens once `onClose` has freed the slot a previous close still holds. The caller closes the socket. */
  private def openWhenAdmitted(relay: Relay, headers: Seq[(String, String)]): RawClient =
    openWhenAdmitted(relay = relay, headers = headers, deadlineNanos = System.nanoTime() + AdmitWaitNanos)

  @tailrec
  private def openWhenAdmitted(relay: Relay, headers: Seq[(String, String)], deadlineNanos: Long): RawClient =
    val client = RawUpgrade.open(port = relay.plainPort, path = Client, headers = headers)
    if client.status == 101 then client
    else if client.status == 503 && System.nanoTime() < deadlineNanos then
      client.close()
      Thread.sleep(10)
      openWhenAdmitted(relay = relay, headers = headers, deadlineNanos = deadlineNanos)
    else
      val answered = client.status
      client.close()
      throw AssertionError(s"the upgrade answered $answered")

  private def failWhenAdmitted(relay: Relay, headers: Seq[(String, String)]): Closed =
    failWhenAdmitted(relay = relay, headers = headers, deadlineNanos = System.nanoTime() + AdmitWaitNanos)

  @tailrec
  private def failWhenAdmitted(relay: Relay, headers: Seq[(String, String)], deadlineNanos: Long): Closed =
    Using.resource(RawUpgrade.open(port = relay.plainPort, path = Client, headers = headers)) { client =>
      if client.status == 101 then
        val _ = readHello(client = client)
        client.sendText("""{"op":1,"d":{"rpcVersion":1,"authentication":"wrong"}}""")
        Some(client.awaitClose())
      else if client.status == 503 && System.nanoTime() < deadlineNanos then None
      else throw AssertionError(s"the upgrade answered ${client.status}")
    } match
      case Some(closed) => closed
      case None         =>
        Thread.sleep(10)
        failWhenAdmitted(relay = relay, headers = headers, deadlineNanos = deadlineNanos)

  private val AdmitWaitNanos = 2_000_000_000L

  /** The data route has no waiting session, so it answers 400 when the certificate is the agent's. A 403 or 429 here
    * would be the client allow-list or lockout applied to an agent route.
    */
  private def agentStatus(relay: Relay, path: String, address: String): Int =
    RawUpgrade.status(
      port    = relay.tlsPort,
      path    = path,
      headers = Seq(ClientCert -> AgentText, Addr -> address),
    )
