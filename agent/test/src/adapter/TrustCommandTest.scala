package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.AgentConfigFixture.{fingerprint, withConfigFile, Environment, ExampleYaml, GatewayText}
import com.worxbend.obsctl.agent.Main
import com.worxbend.obsctl.kernel.{CertificateFingerprint, StopSignal}
import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.util.Comparator
import scala.util.Using
import wvlet.uni.test.*

class TrustCommandTest extends UniTest:
  private val Added     = fingerprint(text = "sha256:" + "ab" * 32)
  private val Only      = fingerprint(text = "sha256:" + "cd" * 32)
  private val OwnerOnly = PosixFilePermissions.fromString("rw-------")

  test("trust adds a pin") {
    withConfigFile(yaml = ExampleYaml) { file =>
      val outcome = run(args = Seq("trust", "--config", file.toString, Added.canonical))
      outcome.exitCode shouldBe 0
      outcome.out shouldContain Added.canonical
      outcome.out shouldContain GatewayText
      val trust = TrustFile.location(file.getParent)
      pinsOf(trust) shouldBe Set(fingerprint(text = GatewayText), Added)
      Files.getPosixFilePermissions(trust) shouldBe OwnerOnly
    }
  }

  test("trust --replace replaces the set") {
    withConfigFile(yaml = ExampleYaml) { file =>
      run(args = Seq("trust", "--config", file.toString, Added.canonical)).exitCode shouldBe 0
      val outcome = run(args = Seq("trust", "--replace", Only.canonical, "--config", file.toString))
      outcome.exitCode shouldBe 0
      pinsOf(TrustFile.location(file.getParent)) shouldBe Set(Only)
      Files.getPosixFilePermissions(TrustFile.location(file.getParent)) shouldBe OwnerOnly
    }
  }

  test("an existing trust.yml wins over gateway.certificates") {
    val directory = Files.createTempDirectory("agent-trust-wins")
    try
      val kept = fingerprint(text = "sha256:" + "ab" * 32)
      val seed = fingerprint(text = GatewayText)
      TrustFile.write(file = TrustFile.location(directory), pins = Set(kept)).isRight shouldBe true
      val opened =
        FileRelayPins.open(directory = directory, seed = Set(seed)).fold(error => fail(error.message), identity)
      opened.current shouldBe Set(kept)
    finally deleteTree(directory)
  }

  test("a fingerprint that is not a pin is a usage error") {
    val outcome = run(args = Seq("trust", "--config", "config.yml", "not-a-pin"))
    outcome.exitCode shouldBe 2
    outcome.err shouldContain "sha256:"
  }

  test("trust --help succeeds") {
    run(args = Seq("trust", "--help")).exitCode shouldBe 0
  }

  final private case class Outcome(exitCode: Int, out: String, err: String)

  private def run(args: Seq[String]): Outcome =
    val out  = ByteArrayOutputStream()
    val err  = ByteArrayOutputStream()
    val code = Main.run(
      args        = args,
      environment = Environment,
      gateway     = NoGatewayDialer,
      out         = PrintStream(out, true, UTF_8),
      err         = PrintStream(err, true, UTF_8),
      stop        = StopSignal(),
    )
    Outcome(exitCode = code, out = out.toString(UTF_8), err = err.toString(UTF_8))

  private def pinsOf(file: Path): Set[CertificateFingerprint] =
    TrustFile.load(file = file) match
      case Right(TrustSnapshot.Present(pins, _)) => pins
      case other                                 => fail(s"expected a pin set, got $other")

  private def deleteTree(directory: Path): Unit =
    if Files.exists(directory) then
      Using.resource(Files.walk(directory)) { paths =>
        paths.sorted(Comparator.reverseOrder()).forEach(path => Files.deleteIfExists(path): Unit)
      }
