package com.worxbend.obsctl.e2e

import com.worxbend.obs.websocket.client.{ObsConfig, ObsError, PasswordProvider}
import com.worxbend.obs.websocket.client.protocol.requests.GetVersion
import com.worxbend.obs.websocket.client.transport.sttp.SttpObsClient
import com.worxbend.obsctl.kernel.{Sensitive, StopSignal}
import com.worxbend.obsctl.testkit.{FakeObsServer, FakeObsSettings}
import java.io.{ByteArrayOutputStream, PrintStream}
import java.net.{Inet4Address, NetworkInterface}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.{CompletableFuture, TimeUnit}
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import scala.util.Using
import wvlet.uni.test.*

/** The command the owner runs at CP1, driven as `main` drives it, against an OBS that is already running. */
class LocalStackTest extends UniTest:
  private val GatewayPassword = "local-stack-gateway-pw"
  private val ObsPassword     = "local-stack-obs-pw"

  /** Poll budget. Startup shares the machine with the slow soak, so this is not a product latency bound. */
  private val TimeoutMillis = 30000L

  private val ClientUrl         = """Connect a client to: (ws://\S+)""".r
  private val GeneratedPassword = """Gateway password: +(\S+) \(generated for this run""".r
  private val NetworkWarning    = "use only on a trusted network"

  /** Printed last. The connect line is earlier, and the network warning comes after that line. */
  private val BannerEnd = "Stop with Ctrl-C."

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
    val text = served.out.text
    ClientUrl.findFirstMatchIn(text) match
      case Some(found) if text.contains(BannerEnd)                              => found.group(1)
      case _ if System.currentTimeMillis() > deadline || served.exitCode.isDone =>
        fail(s"LocalStack printed no client address:\n$text${served.err.text}")
      case _ =>
        Thread.sleep(10)
        awaitClientUrl(served = served, deadline = deadline)

  private def obsVersionThrough(clientUrl: String, password: String = GatewayPassword): Either[ObsError, String] =
    val config = ObsConfig(uri = clientUrl, passwordProvider = PasswordProvider.fixed(value = Some(password)))
    SttpObsClient.connect(config = config)(use = _.request(request = GetVersion())).flatten.map(_.obsVersion)

  /** Serves with a fake OBS and the chosen gateway password, runs `body` with the printed client address, then stops. */
  private def withServed[A](args: Seq[String])(body: (Served, String) => A): A =
    val served =
      serve(args = args :+ "--port" :+ "0", environment = Map(LocalStack.GatewayPasswordVariable -> GatewayPassword))
    try body(served, awaitClientUrl(served = served, deadline = System.currentTimeMillis() + TimeoutMillis))
    finally
      served.stop.request()
      served.exitCode.get(TimeoutMillis, TimeUnit.MILLISECONDS): Unit

  /** An IPv4 address of this machine that another machine on its network could dial, if it has one. */
  private def networkAddress(): Option[String] =
    NetworkInterface
      .networkInterfaces()
      .iterator()
      .asScala
      .filter(nic => nic.isUp && !nic.isLoopback)
      .flatMap(_.inetAddresses().iterator().asScala)
      .collectFirst { case address: Inet4Address if !address.isLinkLocalAddress => address.getHostAddress }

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
        served.out.text shouldContain s"Gateway password:    from ${LocalStack.GatewayPasswordVariable}"
        obsVersionThrough(clientUrl = clientUrl) shouldBe Right("31.1.2")
        obs.received.exists(_.text.contains("GetVersion")) shouldBe true
        served.stop.request()
        served.exitCode.get(TimeoutMillis, TimeUnit.MILLISECONDS) shouldBe 0
        served.out.text shouldContain "LocalStack stopped"
    }
  }

  test("a gateway password taken from the environment does not appear in LocalStack's output") {
    withServed(args = Seq()) { (served, clientUrl) =>
      obsVersionThrough(clientUrl = clientUrl) shouldBe Right("31.1.2")
      served.out.text shouldContain s"from ${LocalStack.GatewayPasswordVariable}"
      served.out.text shouldNotContain GatewayPassword
      served.err.text shouldNotContain GatewayPassword
      served.out.text shouldNotContain NetworkWarning
    }
  }

  test("with --host set to an address of this machine a client connects through it, and that address is printed") {
    val host = networkAddress().getOrElse(skip("this machine has no address beyond loopback"))
    withServed(args = Seq("--host", host)) { (served, clientUrl) =>
      clientUrl shouldMatch { case url: String if url.startsWith(s"ws://$host:") => }
      served.out.text shouldContain NetworkWarning
      obsVersionThrough(clientUrl = clientUrl) shouldBe Right("31.1.2")
    }
  }

  test("with a wildcard --host the printed address is one a client can dial, not the wildcard") {
    withServed(args = Seq("--host", "0.0.0.0")) { (served, clientUrl) =>
      clientUrl shouldNotContain "0.0.0.0"
      served.out.text shouldContain "every address of this machine"
      served.out.text shouldContain NetworkWarning
      obsVersionThrough(clientUrl = clientUrl) shouldBe Right("31.1.2")
    }
  }

  test("without OBS_WEBSOCKET_PASSWORD or an OBS URL it starts a fake OBS and prints a generated gateway password") {
    val served    = serve(args = Seq("--port", "0"), environment = Map.empty)
    val clientUrl = awaitClientUrl(served = served, deadline = System.currentTimeMillis() + TimeoutMillis)
    served.out.text shouldContain "started a fake OBS at ws://127.0.0.1:"
    served.out.text shouldContain "OBS reachable: true"
    val printed = GeneratedPassword.findFirstMatchIn(served.out.text).map(_.group(1))
    printed.isDefined shouldBe true
    obsVersionThrough(clientUrl = clientUrl, password = printed.getOrElse("")) shouldBe Right("31.1.2")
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
