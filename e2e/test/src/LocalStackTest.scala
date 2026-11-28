package com.worxbend.obsctl.e2e

import com.worxbend.obs.websocket.client.{ObsConfig, PasswordProvider}
import com.worxbend.obs.websocket.client.protocol.requests.GetVersion
import com.worxbend.obs.websocket.client.transport.sttp.SttpObsClient
import com.worxbend.obsctl.kernel.Sensitive
import com.worxbend.obsctl.relay.adapter.StopSignal
import com.worxbend.obsctl.testkit.{FakeObsServer, FakeObsSettings}
import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{CompletableFuture, TimeUnit}
import scala.annotation.tailrec
import scala.util.Using
import wvlet.uni.test.*

/** The command the owner runs at CP1, driven as `main` drives it, against an OBS that is already running. */
class LocalStackTest extends UniTest:
  private val GatewayPassword = "local-stack-gateway-pw"
  private val ObsPassword     = "local-stack-obs-pw"
  private val TimeoutMillis   = 10000L

  private val ClientUrl = """Connect a client to: (ws://\S+)""".r

  final private class Console:
    private val bytes       = ByteArrayOutputStream()
    val stream: PrintStream = PrintStream(bytes, true, UTF_8)
    def text: String        = bytes.toString(UTF_8)

  final private case class Served(exitCode: CompletableFuture[Int], out: Console, err: Console, stop: StopSignal)

  private def serve(args: Seq[String], environment: Map[String, String]): Served =
    val served = Served(exitCode = CompletableFuture(), out = Console(), err = Console(), stop = StopSignal())
    Thread.ofVirtual().start { () =>
      served.exitCode.complete(
        LocalStack.serve(
          args        = args,
          environment = environment,
          out         = served.out.stream,
          err         = served.err.stream,
          stop        = served.stop,
        )
      ): Unit
    }: Unit
    served

  @tailrec
  private def awaitClientUrl(served: Served, deadline: Long): String =
    ClientUrl.findFirstMatchIn(served.out.text) match
      case Some(found)                                                             => found.group(1)
      case None if System.currentTimeMillis() > deadline || served.exitCode.isDone =>
        fail(s"LocalStack printed no client address:\n${served.out.text}${served.err.text}")
      case None =>
        Thread.sleep(10)
        awaitClientUrl(served = served, deadline = deadline)

  test("LocalStack serves a client against a given OBS URL and stops cleanly when asked") {
    Using.resource(FakeObsServer.start(settings = FakeObsSettings.withPassword(password = Sensitive(ObsPassword)))) {
      obs =>
        val served = serve(
          args        = Seq("--obs-url", obs.url, "--port", "0"),
          environment = Map(
            LocalStack.ObsPasswordVariable     -> ObsPassword,
            LocalStack.GatewayPasswordVariable -> GatewayPassword,
          ),
        )
        val clientUrl = awaitClientUrl(served = served, deadline = System.currentTimeMillis() + TimeoutMillis)
        served.out.text shouldContain s"using the OBS at ${obs.url}"
        served.out.text shouldContain
          s"Gateway password:    $GatewayPassword (from ${LocalStack.GatewayPasswordVariable})"
        val config =
          ObsConfig(uri = clientUrl, passwordProvider = PasswordProvider.fixed(value = Some(GatewayPassword)))
        val version = SttpObsClient.connect(config = config)(use = _.request(request = GetVersion())).flatten
        version.map(_.obsVersion) shouldBe Right("31.1.2")
        obs.received.exists(_.text.contains("GetVersion")) shouldBe true
        served.stop.request()
        served.exitCode.get(TimeoutMillis, TimeUnit.MILLISECONDS) shouldBe 0
        served.out.text shouldContain "LocalStack stopped"
    }
  }

  test("without OBS_WEBSOCKET_PASSWORD or an OBS URL it starts a fake OBS and generates the gateway password") {
    val served = serve(args = Seq("--port", "0"), environment = Map.empty)
    val _      = awaitClientUrl(served = served, deadline = System.currentTimeMillis() + TimeoutMillis)
    served.out.text shouldContain "started a fake OBS at ws://127.0.0.1:"
    served.out.text shouldContain "OBS reachable: true"
    served.out.text shouldContain "generated for this run"
    served.stop.request()
    served.exitCode.get(TimeoutMillis, TimeUnit.MILLISECONDS) shouldBe 0
  }

  test("an unknown argument is a usage error") {
    val served = serve(args = Seq("--obs"), environment = Map.empty)
    served.exitCode.get(TimeoutMillis, TimeUnit.MILLISECONDS) shouldBe 2
    served.err.text shouldContain "usage: LocalStack"
  }

  test("a real OBS URL without OBS_WEBSOCKET_PASSWORD fails to start, naming the variable") {
    val served = serve(args = Seq("--obs-url", "ws://127.0.0.1:1", "--port", "0"), environment = Map.empty)
    served.exitCode.get(TimeoutMillis, TimeUnit.MILLISECONDS) shouldBe 1
    served.err.text shouldContain LocalStack.ObsPasswordVariable
  }
