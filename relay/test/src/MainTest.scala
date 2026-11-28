package com.worxbend.obsctl.relay

import com.worxbend.obsctl.relay.RelayConfigFixture.{
  withConfigFile,
  AgentText,
  ExampleYaml,
  GatewayText,
  LaptopText,
  Password,
}
import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import wvlet.uni.test.*

class MainTest extends UniTest:
  final private case class Outcome(exitCode: Int, out: String, err: String)

  private def runMain(args: Seq[String]): Outcome =
    val out  = ByteArrayOutputStream()
    val err  = ByteArrayOutputStream()
    val code = Main.run(
      args        = args,
      environment = Map.empty,
      out         = PrintStream(out, true, UTF_8),
      err         = PrintStream(err, true, UTF_8),
    )
    Outcome(exitCode = code, out = out.toString(UTF_8), err = err.toString(UTF_8))

  private def check(yaml: String, password: String = Password): Outcome =
    withConfigFile(yaml = yaml, password = password)(file => runMain(args = Seq("check", "--config", file.toString)))

  test("check accepts the example file of SPEC 4.5 and prints what would be applied") {
    val outcome = check(yaml = ExampleYaml)
    outcome.exitCode shouldBe 0
    outcome.err shouldBe ""
    outcome.out shouldContain "listen.host: 127.0.0.1"
    outcome.out shouldContain "listen.plain: port 8455, enabled"
    outcome.out shouldContain "listen.tls: port 8443"
    outcome.out shouldContain s"gateway_certificates: $GatewayText"
    outcome.out shouldContain s"agent.certificates: $AgentText"
    outcome.out shouldContain s"client 'laptop': $LaptopText"
    outcome.out shouldContain "allowed_addresses: every address"
    outcome.out shouldContain "max_pending_handshakes=32"
    outcome.out shouldContain "write_timeout_ms=5000"
    outcome.out shouldContain "shutdown_timeout_ms=5000"
    outcome.out shouldContain "lockout: failures=5, window_s=60, duration_s=60"
  }

  test("check never prints the password") {
    check(yaml = ExampleYaml).out shouldNotContain Password
  }

  test("check fails a fingerprint with two roles, naming it and the roles") {
    val outcome = check(yaml = ExampleYaml.replace(s"[ \"$LaptopText\" ]", s"[ \"$AgentText\" ]"))
    outcome.exitCode shouldBe 1
    outcome.err shouldContain s"$AgentText is registered for the agent and client 'laptop'"
  }

  test("check fails a password under 16 characters, naming the rule") {
    val outcome = check(yaml = ExampleYaml, password = "too-short")
    outcome.exitCode shouldBe 1
    outcome.err shouldContain "'password_file': the password must have at least 16 characters"
    outcome.err shouldNotContain "too-short"
  }

  test("check fails an unknown key, naming it") {
    val outcome = check(yaml = ExampleYaml + "extra: 1\n")
    outcome.exitCode shouldBe 1
    outcome.err shouldContain "unknown key 'extra'"
  }

  test("check without --config is a usage error") {
    val outcome = runMain(args = Seq("check"))
    outcome.exitCode shouldBe 2
    outcome.err shouldContain "config"
  }

  test("an unknown command is a usage error") {
    val outcome = runMain(args = Seq("launch"))
    outcome.exitCode shouldBe 2
    outcome.err shouldContain "launch"
  }
