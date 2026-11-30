package com.worxbend.obsctl.agent

import com.worxbend.obsctl.agent.AgentConfigFixture.{withConfigFile, AgentText, Environment, ExampleYaml}
import com.worxbend.obsctl.agent.adapter.NoGatewayDialer
import com.worxbend.obsctl.agent.domain.GatewayDialer
import com.worxbend.obsctl.kernel.StopSignal
import com.worxbend.obsctl.protocol.tunnel.AgentMessage
import java.io.{ByteArrayOutputStream, PrintStream}
import java.net.ServerSocket
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{CompletableFuture, TimeUnit}
import scala.util.Using
import wvlet.uni.test.*

class MainTest extends UniTest:
  final private case class Outcome(exitCode: Int, out: String, err: String)

  /** OBS on a port nothing listens on, so the probe says unreachable at once. */
  private def yamlWithoutObs: String =
    val closedPort = Using.resource(ServerSocket(0))(_.getLocalPort)
    ExampleYaml.replace("ws://127.0.0.1:4455", s"ws://127.0.0.1:$closedPort")

  private def runMain(args: Seq[String], gateway: GatewayDialer = NoGatewayDialer): Outcome =
    val out  = ByteArrayOutputStream()
    val err  = ByteArrayOutputStream()
    val code = Main.run(
      args        = args,
      environment = Environment,
      gateway     = gateway,
      out         = PrintStream(out, true, UTF_8),
      err         = PrintStream(err, true, UTF_8),
      stop        = StopSignal(),
    )
    Outcome(exitCode = code, out = out.toString(UTF_8), err = err.toString(UTF_8))

  private def runWithConfig(yaml: String): Outcome =
    withConfigFile(yaml = yaml)(file => runMain(args = Seq("run", "--config", file.toString)))

  test("no argument at all is a usage error") {
    val outcome = runMain(args = Seq.empty)
    outcome.exitCode shouldBe 2
    outcome.err shouldContain "no command given"
  }

  test("an unknown command is a usage error") {
    val outcome = runMain(args = Seq("launch"))
    outcome.exitCode shouldBe 2
    outcome.err shouldContain "launch"
  }

  test("run without --config is a usage error") {
    val outcome = runMain(args = Seq("run"))
    outcome.exitCode shouldBe 2
    outcome.err shouldContain "config"
  }

  test("an unknown option or an extra argument is a usage error, naming it") {
    withConfigFile(yaml = ExampleYaml) { file =>
      Seq(
        Seq("run", "--config", file.toString, "--verbose") -> "--verbose",
        Seq("run", "--config", file.toString, "extra")     -> "unexpected argument 'extra'",
        Seq("run", "extra", "--config", file.toString)     -> "unexpected argument 'extra'",
      ) foreach { (args, named) =>
        val outcome = runMain(args = args)
        outcome.exitCode shouldBe 2
        outcome.err shouldContain named
      }
    }
  }

  test("--help shows the commands and succeeds") {
    runMain(args = Seq("--help")).exitCode shouldBe 0
  }

  test("run with an unknown key fails with its name before connecting") {
    val outcome = runWithConfig(yaml = ExampleYaml + "extra: 1\n")
    outcome.exitCode shouldBe 1
    outcome.err shouldContain "unknown key 'extra'"
  }

  test("run fails with 1 when the relay cannot be reached") {
    val outcome = runWithConfig(yaml = yamlWithoutObs)
    outcome.exitCode shouldBe 1
    outcome.err shouldContain "cannot reach the relay"
  }

  test("run says AgentHello, serves until it is told to stop, then finishes with 0") {
    Using.resource(ScriptedRelay.start()) { relay =>
      withConfigFile(yaml = yamlWithoutObs) { file =>
        val out    = ByteArrayOutputStream()
        val stop   = StopSignal()
        val result = CompletableFuture.supplyAsync { () =>
          Main.run(
            args        = Seq("run", "--config", file.toString),
            environment = Environment,
            gateway     = LoopbackGatewayDialer(port = relay.port, certificate = AgentText),
            out         = PrintStream(out, true, UTF_8),
            err         = PrintStream(ByteArrayOutputStream(), true, UTF_8),
            stop        = stop,
          )
        }
        relay.nextMessage() match
          case hello: AgentMessage.AgentHello => hello.obs.reachable shouldBe false
          case other                          => fail(s"expected AgentHello, got $other")
        result.isDone shouldBe false
        stop.request()
        result.get(10, TimeUnit.SECONDS) shouldBe 0
        relay.awaitClose().code shouldBe 1001
        out.toString(UTF_8) shouldContain "obsctl-agent is running; OBS reachable: false"
        out.toString(UTF_8) shouldContain "obsctl-agent stopped"
        stop.awaitFinished()
      }
    }
  }
