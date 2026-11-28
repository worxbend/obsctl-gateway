package com.worxbend.obsctl.relay

import com.worxbend.obsctl.relay.RelayConfigFixture.{
  withConfigFile,
  AgentText,
  ExampleYaml,
  GatewayText,
  LaptopText,
  LoopbackYaml,
  Password,
}
import com.worxbend.obsctl.relay.adapter.StopSignal
import java.io.{ByteArrayOutputStream, PrintStream}
import java.net.{InetAddress, ServerSocket}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{CompletableFuture, TimeUnit}
import scala.util.Using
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
      stop        = StopSignal(),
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

  test("no argument at all is a usage error") {
    val outcome = runMain(args = Seq.empty)
    outcome.exitCode shouldBe 2
    outcome.err shouldContain "no command given"
  }

  test("an unknown option is a usage error, naming it") {
    withConfigFile(yaml = ExampleYaml, password = Password) { file =>
      val outcome = runMain(args = Seq("check", "--config", file.toString, "--verbose"))
      outcome.exitCode shouldBe 2
      outcome.err shouldContain "--verbose"
    }
  }

  test("an extra argument is a usage error, naming it") {
    withConfigFile(yaml = ExampleYaml, password = Password) { file =>
      Seq(Seq("check", "--config", file.toString, "extra"), Seq("check", "extra", "--config", file.toString)) foreach {
        args =>
          val outcome = runMain(args = args)
          outcome.exitCode shouldBe 2
          outcome.err shouldContain "unexpected argument 'extra'"
      }
    }
  }

  test("--help shows the commands and succeeds") {
    runMain(args = Seq("--help")).exitCode shouldBe 0
  }

  test("run without --config is a usage error") {
    val outcome = runMain(args = Seq("run"))
    outcome.exitCode shouldBe 2
    outcome.err shouldContain "config"
  }

  test("run with an invalid configuration fails before listening") {
    withConfigFile(yaml = LoopbackYaml + "extra: 1\n", password = Password) { file =>
      val outcome = runMain(args = Seq("run", "--config", file.toString))
      outcome.exitCode shouldBe 1
      outcome.err shouldContain "unknown key 'extra'"
    }
  }

  test("run serves until it is told to stop, then finishes with 0") {
    withConfigFile(yaml = LoopbackYaml, password = Password) { file =>
      val out    = ByteArrayOutputStream()
      val stop   = StopSignal()
      val result = CompletableFuture.supplyAsync { () =>
        Main.run(
          args        = Seq("run", "--config", file.toString),
          environment = Map.empty,
          out         = PrintStream(out, true, UTF_8),
          err         = PrintStream(ByteArrayOutputStream(), true, UTF_8),
          stop        = stop,
        )
      }
      val deadline = System.nanoTime() + 5_000_000_000L
      while !out.toString(UTF_8).contains("is running") && System.nanoTime() < deadline do Thread.sleep(10)
      out.toString(UTF_8) shouldMatch {
        case started
            if "obsctl-relay is running on 127.0.0.1: plain port [0-9]+, tls-side port [0-9]+\n".r
              .findFirstIn(started)
              .isDefined =>
      }
      result.isDone shouldBe false
      stop.request()
      result.get(10, TimeUnit.SECONDS) shouldBe 0
      out.toString(UTF_8) shouldContain "obsctl-relay stopped"
      stop.awaitFinished()
    }
  }

  test("a listener that cannot bind ends run with one line naming host and port, and exit code 3") {
    Using.resource(ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) { taken =>
      val port = taken.getLocalPort
      withConfigFile(yaml = LoopbackYaml.replaceFirst("port: 0", s"port: $port"), password = Password) { file =>
        val outcome = runMain(args = Seq("run", "--config", file.toString))
        outcome.exitCode shouldBe 3
        outcome.err.linesIterator.toList shouldMatch { case List(line) =>
          line shouldContain s"cannot listen on 127.0.0.1:$port (plain listener)"
        }
        outcome.out shouldNotContain "is running"
      }
    }
  }
