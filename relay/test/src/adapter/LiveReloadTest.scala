package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.protocol.obs.{HandshakeCodec, Hello, Identified, ObsAuthentication}
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, ObsStatus, RelayMessage, TunnelProtocol}
import com.worxbend.obsctl.relay.RelayConfigFixture.{
  digest,
  fingerprint,
  AgentText,
  GatewayText,
  LaptopText,
  LoopbackYaml,
  Password,
}
import com.worxbend.obsctl.relay.RelayDesign
import com.worxbend.obsctl.relay.domain.RelayConfigSource
import java.io.IOException
import java.net.{InetSocketAddress, Socket}
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.SecureRandom
import java.util.Comparator
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.{Handler, Level, Logger, LogRecord}
import scala.jdk.CollectionConverters.*
import wvlet.uni.test.*

/** A changed `relay.yml` or password file applies within 5 s, on loopback, without restarting the process (SPEC 4.5,
  * 4.6, S12 without the edge).
  */
class LiveReloadTest extends UniTest:
  private val OwnerOnly       = PosixFilePermissions.fromString("rw-------")
  private val Client          = TunnelProtocol.Routes.Client
  private val ClientCert      = TunnelProtocol.Headers.ClientCert
  private val ReloadNanos     = 5_000_000_000L
  private val PhoneText       = digest(start = "c0de")
  private val Stranger        = digest(start = "ab12")
  private val SecondGateway   = digest(start = "aa11")
  private val NewPassword     = "replacement-battery-staple"
  private val ShortPassword   = "zz-short-pw"
  private val Frame           = """{"op":6,"d":{"requestType":"GetVersion","requestId":"live"}}"""
  private val IdentifiedText  = HandshakeCodec.encodeIdentified(identified = Identified(negotiatedRpcVersion = 1))
  private val AgentRemoved    = "the agent certificate was removed"
  private val GenerousLockout = LoopbackYaml.replace(
    "lockout: { failures: 5, window_s: 60, duration_s: 60 }",
    "lockout: { failures: 50, window_s: 60, duration_s: 60 }",
  )

  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )

  final private case class Relay(
    plainPort:    Int,
    tlsPort:      Int,
    source:       RelayConfigSource,
    configFile:   Path,
    passwordFile: Path,
  )

  final private case class Paired(client: RawClient, data: ScriptedData)

  test("a replaced client fingerprint takes effect within 5 s and the removed session closes with 4011") {
    withRelay(yaml = LoopbackYaml) { relay =>
      val agent = greet(port = relay.tlsPort)
      val held  = RawUpgrade.open(port = relay.tlsPort, path = Client, headers = Seq(ClientCert -> LaptopText))
      try
        held.status shouldBe 101
        val deadline = System.nanoTime() + ReloadNanos
        replaceFile(
          path = relay.configFile,
          text = LoopbackYaml.replace(
            s"""    certificates: [ "$LaptopText" ]""",
            s"""    certificates: [ "$PhoneText" ]""",
          ),
        )
        held.awaitCloseWithin(timeoutMillis = remainingMillis(deadlineNanos = deadline)) shouldBe
          Closed(code = 4011, reason = "certificate removed")
        status(port = relay.tlsPort, certificate = PhoneText) shouldBe 101
        status(port = relay.tlsPort, certificate = LaptopText) shouldBe 403
      finally
        held.close()
        agent.close()
    }
  }

  test("an invalid configuration file is rejected and the running one stays") {
    withRelay(yaml = LoopbackYaml) { relay =>
      val agent = greet(port = relay.tlsPort)
      val held  = RawUpgrade.open(port = relay.tlsPort, path = Client, headers = Seq(ClientCert -> LaptopText))
      try
        held.status shouldBe 101
        val deadline = System.nanoTime() + ReloadNanos
        val lines    = logged {
          replaceFile(path  = relay.configFile, text               = s"$LoopbackYaml\nextra: 1\n")
          awaitLog(includes = "unknown key 'extra'", deadlineNanos = deadline)
        }
        lines.exists(_.contains("the running configuration stays")) shouldBe true
        staysOpen(client = held) shouldBe true
        status(port = relay.tlsPort, certificate = LaptopText) shouldBe 101
        status(port = relay.tlsPort, certificate = Stranger) shouldBe 403
      finally
        held.close()
        agent.close()
    }
  }

  test("a too-short password file is rejected without logging the password and the running password stays") {
    withRelay(yaml = LoopbackYaml) { relay =>
      val agent = greet(port = relay.tlsPort)
      try
        val deadline = System.nanoTime() + ReloadNanos
        val lines    = logged {
          replaceFile(path  = relay.passwordFile, text                = s"$ShortPassword\n")
          awaitLog(includes = "at least 16 characters", deadlineNanos = deadline)
        }
        lines.exists(_.contains("at least 16 characters")) shouldBe true
        lines.exists(_.contains(ShortPassword)) shouldBe false
        opensWith(port = relay.tlsPort, certificate = LaptopText, password = Password, agent = agent) shouldBe true
      finally agent.close()
    }
  }

  test("removing the agent's fingerprint closes its channels with 1008 and client sessions with 1012 within 5 s") {
    withRelay(yaml = LoopbackYaml) { relay =>
      val agent  = greet(port = relay.tlsPort)
      val paired = identify(port = relay.plainPort, headers = Seq.empty, agent = agent)
      try
        val deadline = System.nanoTime() + ReloadNanos
        replaceFile(
          path = relay.configFile,
          text = LoopbackYaml.replace(s"""certificates: [ "$AgentText" ]""", "certificates: [ ]"),
        )
        paired.data.awaitClose(timeoutMillis = remainingMillis(deadlineNanos = deadline).toLong) shouldBe
          Closed(code = 1008, reason = AgentRemoved)
        agent.awaitClose(timeoutMillis = remainingMillis(deadlineNanos = deadline).toLong) shouldBe
          Closed(code = 1008, reason = AgentRemoved)
        paired.client.awaitCloseWithin(timeoutMillis = remainingMillis(deadlineNanos = deadline)) shouldBe
          Closed(code = 1012, reason = AgentRemoved)
      finally
        paired.client.close()
        paired.data.close(code = 1000, reason = "test done")
        agent.close()
    }
  }

  test("switching the plain door off closes its sessions with 1012") {
    withRelay(yaml = LoopbackYaml) { relay =>
      val agent = greet(port = relay.tlsPort)
      val plain = identify(port = relay.plainPort, headers = Seq.empty, agent = agent)
      val tls   = identify(port = relay.tlsPort, headers = Seq(ClientCert -> LaptopText), agent = agent)
      try
        val deadline = System.nanoTime() + ReloadNanos
        replaceFile(path = relay.configFile, text = LoopbackYaml.replace("enabled: true", "enabled: false"))
        plain.client.awaitCloseWithin(timeoutMillis = remainingMillis(deadlineNanos = deadline)) shouldBe
          Closed(code = 1012, reason = "the plain door is switched off")
        awaitRefused(port = relay.plainPort, deadlineNanos = deadline)
        tls.client.sendText(Frame)
        tls.data.nextText() shouldBe Frame
      finally
        plain.client.close()
        tls.client.close()
        agent.close()
    }
  }

  test("a new password file applies to new connections and leaves an open session relaying") {
    withRelay(yaml = GenerousLockout) { relay =>
      val agent  = greet(port = relay.tlsPort)
      val paired = identify(port = relay.tlsPort, headers = Seq(ClientCert -> LaptopText), agent = agent)
      try
        val deadline = System.nanoTime() + ReloadNanos
        replaceFile(path = relay.passwordFile, text = s"$NewPassword\n")
        var opened   = false
        while !opened && System.nanoTime() < deadline do
          opened = opensWith(port = relay.tlsPort, certificate = LaptopText, password = NewPassword, agent = agent)
        opened shouldBe true
        paired.client.sendText(Frame)
        paired.data.nextText() shouldBe Frame
        authentication(port = relay.tlsPort, certificate = LaptopText, password = Password) shouldBe
          Closed(code = 4009, reason = "authentication failed")
      finally
        paired.client.close()
        agent.close()
    }
  }

  test("a changed restart-only key is logged as needing a restart and stays unchanged") {
    withRelay(yaml = LoopbackYaml) { relay =>
      val deadline = System.nanoTime() + ReloadNanos
      val lines    = logged {
        replaceFile(path = relay.configFile, text = LoopbackYaml.replace("host: 127.0.0.1", "host: localhost"))
        awaitLog(includes = "restart required to apply listen.host", deadlineNanos = deadline)
      }
      lines.exists(_.contains("restart required to apply listen.host")) shouldBe true
      relay.source.current.listen.host shouldBe "127.0.0.1"
    }
  }

  test("a changed gateway certificate list is sent as TrustUpdate and TrustAck is logged") {
    withRelay(yaml = LoopbackYaml) { relay =>
      val agent = greet(port = relay.tlsPort)
      try
        val deadline = System.nanoTime() + ReloadNanos
        val added    = LoopbackYaml.replace(
          s"  - $GatewayText",
          s"  - $GatewayText\n  - $SecondGateway",
        )
        replaceFile(path = relay.configFile, text = added)
        val update = awaitMessage(agent = agent, deadlineNanos = deadline)
        update shouldBe RelayMessage.TrustUpdate(
          gatewayCertificates = Set(fingerprint(GatewayText), fingerprint(SecondGateway))
        )
        val pins  = Seq(fingerprint(GatewayText), fingerprint(SecondGateway)).map(_.canonical).sorted.mkString(",")
        val lines = logged {
          agent.send(message =
            AgentMessage.TrustAck(
              gatewayCertificates = Set(fingerprint(SecondGateway), fingerprint(GatewayText))
            )
          )
          awaitLog(includes = s"trust_ack pins=$pins", deadlineNanos = System.nanoTime() + ReloadNanos)
        }
        lines.exists(_ == s"trust_ack pins=$pins") shouldBe true
      finally agent.close()
    }
  }

  private def withRelay[A](yaml: String)(body: Relay => A): A =
    val directory = Files.createTempDirectory("relay-reload")
    try
      val configFile   = directory.resolve("relay.yml")
      val passwordFile = directory.resolve("gateway_password")
      val _            = Files.writeString(passwordFile, s"$Password\n")
      Files.setPosixFilePermissions(passwordFile, OwnerOnly): Unit
      val _      = Files.writeString(configFile, yaml)
      val config = RelayConfigReader(environment = Map.empty, random = SecureRandom())
        .read(file = configFile)
        .fold(error => throw IllegalStateException(error.message), identity)
      RelayDesign
        .watching(config = config, file = configFile, environment = Map.empty, random = SecureRandom())
        .withSession { session =>
          val ports = session.build[RelayListeners].ports.getOrElse(throw AssertionError("the listeners did not start"))
          body(
            Relay(
              plainPort    = ports.plain.getOrElse(throw AssertionError("the plain listener did not start")),
              tlsPort      = ports.tls,
              source       = session.build[RelayConfigSource],
              configFile   = configFile,
              passwordFile = passwordFile,
            )
          )
        }
    finally Files.walk(directory).sorted(Comparator.reverseOrder()).forEach(path => Files.delete(path))

  private def greet(port: Int): ScriptedAgent =
    val agent = ScriptedAgent.connect(port = port, certificate = AgentText)
    agent.send(message =
      AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = "0.1.0", obs = obsUp)
    )
    agent.nextMessage() shouldMatch { case _: RelayMessage.Welcome => }
    agent

  private def identify(port: Int, headers: Seq[(String, String)], agent: ScriptedAgent): Paired =
    val client = RawUpgrade.open(port = port, path = Client, headers = headers)
    client.status shouldBe 101
    val hello = HandshakeCodec
      .decodeHello(text = client.nextText())
      .fold(error => throw AssertionError(error.toString), identity)
    client.sendText(identifyText(password = Password, hello = hello))
    val open = agent.nextOpenSession()
    val data = agent.openData(sessionId = open.sessionId)
    agent.send(message = AgentMessage.SessionReady(sessionId = open.sessionId, negotiatedRpcVersion = 1))
    client.nextText() shouldBe IdentifiedText
    Paired(client = client, data = data)

  private def opensWith(port: Int, certificate: String, password: String, agent: ScriptedAgent): Boolean =
    val client = RawUpgrade.open(port = port, path = Client, headers = Seq(ClientCert -> certificate))
    try
      if client.status != 101 then false
      else
        val hello = HandshakeCodec
          .decodeHello(text = client.nextText())
          .fold(error => throw AssertionError(error.toString), identity)
        client.sendText(identifyText(password = password, hello = hello))
        agent.pollMessage(timeoutMillis = 800) match
          case Some(_: RelayMessage.OpenSession) =>
            client.close()
            val _ = agent.pollMessage(timeoutMillis = 500)
            true
          case Some(other) => throw AssertionError(s"expected OpenSession or silence, got $other")
          case None        => false
    finally client.close()

  private def authentication(port: Int, certificate: String, password: String): Closed =
    val client = RawUpgrade.open(port = port, path = Client, headers = Seq(ClientCert -> certificate))
    try
      val hello = HandshakeCodec
        .decodeHello(text = client.nextText())
        .fold(error => throw AssertionError(error.toString), identity)
      client.sendText(identifyText(password = password, hello = hello))
      client.awaitClose()
    finally client.close()

  private def identifyText(password: String, hello: Hello): String =
    val response = ObsAuthentication.respond(
      password   = Sensitive(password),
      parameters = hello.authentication.getOrElse(throw AssertionError("the relay's Hello asks for no password")),
    )
    s"""{"op":1,"d":{"rpcVersion":1,"authentication":"$response","eventSubscriptions":33}}"""

  private def status(port: Int, certificate: String): Int =
    RawUpgrade.status(port = port, path = Client, headers = Seq(ClientCert -> certificate))

  private def replaceFile(path: Path, text: String): Unit =
    val temporary = path.resolveSibling(s"${path.getFileName}.tmp")
    val _         = Files.writeString(temporary, text)
    Files.setPosixFilePermissions(temporary, OwnerOnly): Unit
    val _ = Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)

  private def remainingMillis(deadlineNanos: Long): Int =
    val left = (deadlineNanos - System.nanoTime()) / 1_000_000L
    if left < 1 then 1 else if left > Int.MaxValue then Int.MaxValue else left.toInt

  private def staysOpen(client: RawClient): Boolean =
    try
      val closed = client.awaitCloseWithin(timeoutMillis = 200)
      throw AssertionError(s"the session closed with ${closed.code} ${closed.reason}")
    catch case _: java.net.SocketTimeoutException => true

  private def awaitRefused(port: Int, deadlineNanos: Long): Unit =
    while !refused(port = port) && System.nanoTime() < deadlineNanos do Thread.sleep(20)
    refused(port = port) shouldBe true

  private def refused(port: Int): Boolean =
    val socket = Socket()
    try
      socket.connect(InetSocketAddress("127.0.0.1", port), 200)
      false
    catch case _: IOException => true
    finally socket.close()

  private def awaitLog(includes: String, deadlineNanos: Long): Unit =
    val root = Logger.getLogger("")
    while
      !root.getHandlers.exists(handler =>
        handler.isInstanceOf[Collecting] && handler.asInstanceOf[Collecting].has(includes)
      )
      && System.nanoTime() < deadlineNanos
    do Thread.sleep(20)

  private def awaitMessage(agent: ScriptedAgent, deadlineNanos: Long): RelayMessage =
    var found: Option[RelayMessage] = None
    while found.isEmpty && System.nanoTime() < deadlineNanos do
      found = agent.pollMessage(timeoutMillis = 200)
    found.getOrElse(throw AssertionError("no control message within 5 s"))

  private def logged[A](body: => A): Vector[String] =
    val handler = Collecting()
    val root    = Logger.getLogger("")
    root.addHandler(handler)
    try
      val _ = body
      handler.lines
    finally root.removeHandler(handler)

  final private class Collecting extends Handler:
    private val records = ConcurrentLinkedQueue[String]()

    setLevel(Level.ALL)

    def lines: Vector[String] = records.asScala.toVector

    def has(includes: String): Boolean = records.asScala.exists(_.contains(includes))

    override def publish(record: LogRecord): Unit = records.add(record.getMessage): Unit

    override def flush(): Unit = ()

    override def close(): Unit = ()
