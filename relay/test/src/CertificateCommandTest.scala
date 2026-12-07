package com.worxbend.obsctl.relay

import com.worxbend.obsctl.kernel.{PemCertificate, StopSignal}
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, ObsStatus, RelayMessage, TunnelProtocol}
import com.worxbend.obsctl.relay.RelayConfigFixture.{
  AgentText,
  ExampleYaml,
  GatewayText,
  LaptopText,
  LoopbackYaml,
  Password,
}
import com.worxbend.obsctl.relay.adapter.{RawUpgrade, RelayConfigReader, RelayListeners, ScriptedAgent}
import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.security.SecureRandom
import java.util.Comparator
import scala.jdk.CollectionConverters.*
import wvlet.uni.test.*

/** SPEC 4.5 certificate commands. The running relay is the one T3.4 already reloads. */
class CertificateCommandTest extends UniTest:
  private val OwnerOnly   = PosixFilePermissions.fromString("rw-------")
  private val ReloadNanos = 5_000_000_000L
  private val Client      = TunnelProtocol.Routes.Client
  private val ClientCert  = TunnelProtocol.Headers.ClientCert
  private val Comments    = Seq(
    "# the Compose file sets 0.0.0.0 on the private network",
    "# false switches ws:// off",
    "# the relay's own certificate; sent to the agent as its pin set",
    "# CIDR list for clients; empty allows every address",
    "# the agent",
  )

  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )

  test("fingerprint prints the canonical fingerprint and the expiry date") {
    val certificate = certificateFile(name = "client-a.crt")
    val read        = PemCertificate.read(file = certificate).fold(error => fail(error.message), identity)
    val outcome     = run(args = Seq("fingerprint", certificate.toString))

    outcome.exitCode shouldBe 0
    outcome.err shouldBe ""
    outcome.out shouldBe s"${read.fingerprint.canonical}\nexpires ${read.expiresAt}\n"
    outcome.out shouldNotContain "PRIVATE KEY"
  }

  test("fingerprint does not print a private key") {
    val outcome = run(args = Seq("fingerprint", certificateFile(name = "client-a.key").toString))
    outcome.exitCode shouldBe 1
    outcome.out shouldNotContain "PRIVATE KEY"
    outcome.err shouldNotContain "PRIVATE KEY"
  }

  test("cert list lists registered fingerprints by role and name") {
    withConfigFile(yaml = commented(yaml = ExampleYaml)) { file =>
      val outcome = run(args = Seq("cert", "list", "--config", file.toString))
      outcome.exitCode shouldBe 0
      outcome.err shouldBe ""
      outcome.out shouldNotContain Password
      outcome.out.linesIterator.toList shouldBe Seq(
        s"gateway $GatewayText",
        s"agent $AgentText",
        s"client laptop $LaptopText",
      )
    }
  }

  test("cert add and cert remove change only the intended entries and keep comments") {
    withConfigFile(yaml = commented(yaml = ExampleYaml)) { file =>
      val phone   = loadedCertificate(name = "client-b.crt")
      val agent   = loadedCertificate(name = "agent.crt")
      val gateway = loadedCertificate(name = "relay.crt")

      succeed(add(file = file, holder = Seq("--client", "phone"), certificate = phone.file))
      kept(file   = file, present = Seq(phone.fingerprint, "name: phone"))
      listed(file = file, line    = s"client phone ${phone.fingerprint}")

      succeed(add(file = file, holder = Seq("--agent"), certificate = agent.file))
      kept(file   = file, present = Seq(agent.fingerprint, LaptopText))
      listed(file = file, line    = s"agent ${agent.fingerprint}")

      succeed(add(file = file, holder = Seq("--gateway"), certificate = gateway.file))
      kept(file   = file, present = Seq(gateway.fingerprint, AgentText))
      listed(file = file, line    = s"gateway ${gateway.fingerprint}")

      succeed(remove(file = file, fingerprint = phone.fingerprint))
      succeed(remove(file = file, fingerprint = agent.fingerprint))
      succeed(remove(file = file, fingerprint = gateway.fingerprint))

      val text = Files.readString(file)
      text shouldNotContain phone.fingerprint
      text shouldNotContain agent.fingerprint
      text shouldNotContain gateway.fingerprint
      kept(file   = file, present = Seq(GatewayText, AgentText, LaptopText, s"""[ "$LaptopText" ]"""))
      listed(file = file, line    = s"client laptop $LaptopText")
      run(args = Seq("cert", "list", "--config", file.toString)).out.linesIterator.toList shouldBe Seq(
        s"gateway $GatewayText",
        s"agent $AgentText",
        s"client laptop $LaptopText",
      )
      noTemporaryFile(directory = file.getParent)
    }
  }

  test("adding a fingerprint that already has another role fails with a clear message") {
    withConfigFile(yaml = commented(yaml = ExampleYaml)) { file =>
      val phone = loadedCertificate(name = "client-b.crt")
      succeed(add(file = file, holder = Seq("--client", "phone"), certificate = phone.file))
      val afterAdd = Files.readString(file)

      val outcome = add(file = file, holder = Seq("--agent"), certificate = phone.file)
      outcome.exitCode shouldBe 1
      outcome.err shouldContain phone.fingerprint
      outcome.err shouldContain "exactly one role"
      outcome.err shouldContain "client 'phone'"
      outcome.err shouldContain "the agent"
      outcome.err shouldNotContain Password
      outcome.out shouldNotContain "PRIVATE KEY"
      Files.readString(file) shouldBe afterAdd
    }
  }

  test("a running relay accepts a cert add and refuses that fingerprint after cert remove within 5 s") {
    withRelay { relay =>
      val agent = greet(port = relay.tlsPort)
      try
        val phone = loadedCertificate(name = "client-b.crt")
        succeed(add(file = relay.configFile, holder = Seq("--client", "phone"), certificate = phone.file))
        awaitStatus(port = relay.tlsPort, fingerprint = phone.fingerprint, expected = 101)
        status(port = relay.tlsPort, fingerprint = LaptopText) shouldBe 101

        succeed(remove(file = relay.configFile, fingerprint = phone.fingerprint))
        awaitStatus(port = relay.tlsPort, fingerprint = phone.fingerprint, expected = 403)
        status(port = relay.tlsPort, fingerprint = LaptopText) shouldBe 101
      finally agent.close()
    }
  }

  test("cert add of a fingerprint already registered for that holder leaves the file unchanged") {
    withConfigFile(yaml = commented(yaml = ExampleYaml)) { file =>
      val phone = loadedCertificate(name = "client-b.crt")
      succeed(add(file = file, holder = Seq("--client", "phone"), certificate = phone.file))
      val once    = Files.readString(file)
      val outcome = add(file = file, holder = Seq("--client", "phone"), certificate = phone.file)
      succeed(outcome)
      Files.readString(file) shouldBe once
    }
  }

  test("cert remove of an unregistered fingerprint fails and leaves the file unchanged") {
    withConfigFile(yaml = commented(yaml = ExampleYaml)) { file =>
      val before   = Files.readString(file)
      val stranger = loadedCertificate(name = "stranger.crt")
      val outcome  = remove(file = file, fingerprint = stranger.fingerprint)
      outcome.exitCode shouldBe 1
      outcome.err shouldContain "is not registered"
      outcome.err shouldContain stranger.fingerprint
      Files.readString(file) shouldBe before
    }
  }

  test("a missing certificate argument is a usage error") {
    run(args = Seq("fingerprint")).exitCode shouldBe 2
    run(args = Seq("cert")).exitCode shouldBe 2
    run(args = Seq("cert", "add", "--agent")).exitCode shouldBe 2
    run(args = Seq("cert", "remove", "not-a-fingerprint", "--config", "relay.yml")).exitCode shouldBe 2
    run(args = Seq("cert", "list")).exitCode shouldBe 2
  }

  test("certificate command help succeeds") {
    run(args = Seq("fingerprint", "--help")).exitCode shouldBe 0
    run(args = Seq("cert", "--help")).exitCode shouldBe 0
    run(args = Seq("cert", "add", "--help")).exitCode shouldBe 0
  }

  final private case class Outcome(exitCode: Int, out: String, err: String)

  final private case class LoadedCertificate(file: Path, fingerprint: String)

  final private case class Running(tlsPort: Int, configFile: Path)

  private def succeed(outcome: Outcome): Unit =
    outcome.err shouldBe ""
    outcome.exitCode shouldBe 0

  private def add(file: Path, holder: Seq[String], certificate: Path): Outcome =
    run(args = Seq("cert", "add") ++ holder ++ Seq(certificate.toString, "--config", file.toString))

  private def remove(file: Path, fingerprint: String): Outcome =
    run(args = Seq("cert", "remove", fingerprint, "--config", file.toString))

  private def listed(file: Path, line: String): Unit =
    val outcome = run(args = Seq("cert", "list", "--config", file.toString))
    outcome.exitCode shouldBe 0
    outcome.out.linesIterator.toList shouldContain line

  private def kept(file: Path, present: Seq[String]): Unit =
    val text = Files.readString(file)
    Comments.foreach(comment => text shouldContain comment)
    present.foreach(piece => text shouldContain piece)
    text shouldContain GatewayText
    text shouldContain AgentText
    text shouldContain LaptopText
    noTemporaryFile(directory = file.getParent)

  private def noTemporaryFile(directory: Path): Unit =
    val names = scala.util.Using.resource(Files.list(directory)) { listing =>
      listing.iterator.asScala.map(_.getFileName.toString).toSeq
    }
    names.exists(name => name.contains(".tmp") || name.startsWith(".relay-")) shouldBe false

  private def commented(yaml: String): String =
    yaml.replace(
      s"""certificates: [ "$AgentText" ]""",
      s"""certificates: [ "$AgentText" ]   # the agent""",
    )

  private def awaitStatus(port: Int, fingerprint: String, expected: Int): Unit =
    val deadline = System.nanoTime() + ReloadNanos
    var seen     = status(port = port, fingerprint = fingerprint)
    while seen != expected && System.nanoTime() < deadline do
      Thread.sleep(20)
      seen = status(port = port, fingerprint = fingerprint)
    seen shouldBe expected

  private def status(port: Int, fingerprint: String): Int =
    RawUpgrade.status(port = port, path = Client, headers = Seq(ClientCert -> fingerprint))

  private def greet(port: Int): ScriptedAgent =
    val agent = ScriptedAgent.connect(port = port, certificate = AgentText)
    agent.send(message =
      AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = "0.1.0", obs = obsUp)
    )
    agent.nextMessage() shouldMatch { case _: RelayMessage.Welcome => }
    agent

  private def withRelay[A](body: Running => A): A =
    val directory = Files.createTempDirectory("relay-cert")
    try
      val configFile   = directory.resolve("relay.yml")
      val passwordFile = directory.resolve("gateway_password")
      val _            = Files.writeString(passwordFile, s"$Password\n")
      Files.setPosixFilePermissions(passwordFile, OwnerOnly): Unit
      val _      = Files.writeString(configFile, LoopbackYaml)
      val config = RelayConfigReader(environment = Map.empty, random = SecureRandom())
        .read(file = configFile)
        .fold(error => throw IllegalStateException(error.message), identity)
      RelayDesign
        .watching(config = config, file = configFile, environment = Map.empty, random = SecureRandom())
        .withSession { session =>
          val ports = session.build[RelayListeners].ports.getOrElse(throw AssertionError("the listeners did not start"))
          body(Running(tlsPort = ports.tls, configFile = configFile))
        }
    finally Files.walk(directory).sorted(Comparator.reverseOrder()).forEach(path => Files.delete(path))

  private def withConfigFile[A](yaml: String)(body: Path => A): A =
    RelayConfigFixture.withConfigFile(yaml = yaml, password = Password)(body)

  private def loadedCertificate(name: String): LoadedCertificate =
    val file = certificateFile(name = name)
    val read = PemCertificate.read(file = file).fold(error => fail(error.message), identity)
    LoadedCertificate(file = file, fingerprint = read.fingerprint.canonical)

  private def certificateFile(name: String): Path =
    val relative = Path.of("testkit", "resources", "certs", name)
    Iterator
      .iterate(Path.of("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .map(_.resolve(relative))
      .find(Files.isRegularFile(_))
      .getOrElse(throw IllegalStateException(s"test certificate $name is not under testkit/resources/certs"))

  private def run(args: Seq[String]): Outcome =
    val out  = ByteArrayOutputStream()
    val err  = ByteArrayOutputStream()
    val code = Main.run(
      args        = args,
      environment = Map.empty,
      out         = PrintStream(out, true, UTF_8),
      err         = PrintStream(err, true, UTF_8),
      stop        = StopSignal(),
    )
    Outcome(exitCode = code, out = out.toString(UTF_8), err = err.toString(UTF_8))
