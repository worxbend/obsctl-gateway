package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.StopSignal
import com.worxbend.obsctl.protocol.tunnel.{AgentMessage, ObsStatus, RelayMessage, ShutdownReason, TunnelProtocol}
import com.worxbend.obsctl.relay.RelayConfigFixture.{load, withConfigFile, AgentText, LoopbackYaml, Password}
import com.worxbend.obsctl.relay.application.AgentControl
import com.worxbend.obsctl.relay.{Main, RelayDesign}
import java.io.{ByteArrayOutputStream, PrintStream}
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.util.concurrent.{CompletableFuture, TimeUnit}
import scala.util.Using
import wvlet.uni.test.*

/** Shutdown and `GET /healthz` on loopback (SPEC 4.2 rule 8, 4.4 Health, 4.5). */
class DrainHealthTest extends UniTest:
  private val ShutdownTimeoutMillis = 1000L
  private val Health                = TunnelProtocol.Routes.Health
  private val ClientCert            = TunnelProtocol.Headers.ClientCert

  private val drained = Closed(code = AgentControl.ServiceRestart, reason = AgentControl.StoppingReason)

  private val obsUp = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("31.0.2"),
    obsWebSocketVersion = Some("5.5.4"),
    rpcVersion          = Some(1),
  )

  private val shutdownYaml: String =
    LoopbackYaml
      .replace("shutdown_timeout_ms: 5000", s"shutdown_timeout_ms: $ShutdownTimeoutMillis")
      .replace("ping_interval_ms: 5000", "ping_interval_ms: 60000")
      .replace("identify_timeout_ms: 5000", "identify_timeout_ms: 60000")
      .replace("write_timeout_ms: 5000", "write_timeout_ms: 1000")

  private val runningLine = "plain port ([0-9]+), tls-side port ([0-9]+)".r

  test("a termination signal closes every client session with 1012 within the shutdown timeout") {
    withConfigFile(yaml = shutdownYaml, password = Password) { file =>
      val out  = ByteArrayOutputStream()
      val stop = StopSignal()
      val exit = CompletableFuture.supplyAsync { () =>
        Main.run(
          args        = Seq("run", "--config", file.toString),
          environment = Map.empty,
          out         = PrintStream(out, true, UTF_8),
          err         = PrintStream(ByteArrayOutputStream(), true, UTF_8),
          stop        = stop,
        )
      }
      try
        val (plainPort, tlsPort) = awaitPorts(out = out)
        val agent                = ScriptedAgent.connect(port = tlsPort, certificate = AgentText)
        try
          agent.send(message =
            AgentMessage.AgentHello(protocolVersion = TunnelProtocol.Version, agentVersion = "0.1.0", obs = obsUp)
          )
          agent.nextMessage() shouldMatch { case _: RelayMessage.Welcome => }
          val clients = Seq(
            RawUpgrade.open(port = plainPort, path = TunnelProtocol.Routes.Client, headers = Seq.empty),
            RawUpgrade.open(port = plainPort, path = TunnelProtocol.Routes.Client, headers = Seq.empty),
          )
          try
            clients.map(_.status) shouldBe Seq(101, 101)
            val startedNanos = System.nanoTime()
            stop.request()
            val closes        = clients.map(_.awaitClose())
            val elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L
            closes shouldBe Seq(drained, drained)
            if elapsedMillis > ShutdownTimeoutMillis then
              throw AssertionError(
                s"sessions closed after ${elapsedMillis}ms; shutdown_timeout_ms is $ShutdownTimeoutMillis"
              )
            agent.nextMessage() shouldBe RelayMessage.Shutdown(reason = ShutdownReason.Draining)
            agent.awaitClose() shouldBe Closed(code = AgentControl.SilenceCode, reason = AgentControl.StoppingReason)
          finally clients.foreach(_.close())
        finally agent.close()
      finally
        stop.request()
        exit.get(15, TimeUnit.SECONDS) shouldBe 0
    }
  }

  test("GET /healthz answers 200 without a fingerprint while every enabled listener is up") {
    withListeners(yaml = LoopbackYaml) { (_, ports) =>
      val plain = ports.plain.getOrElse(throw AssertionError("the plain listener did not start"))
      httpStatus(port = ports.tls, path = Health) shouldBe 200
      httpStatus(port = ports.tls, path = Health, headers = Seq(ClientCert -> "not-a-fingerprint")) shouldBe 200
      httpStatus(port = plain, path = Health) shouldBe 404
      RawUpgrade.status(port = ports.tls, path = TunnelProtocol.Routes.Control, headers = Seq.empty) shouldBe 403
    }
  }

  test("GET /healthz answers 200 when the plain listener is switched off") {
    withListeners(yaml = LoopbackYaml.replace("enabled: true", "enabled: false")) { (_, ports) =>
      ports.plain shouldBe None
      httpStatus(port = ports.tls, path = Health) shouldBe 200
    }
  }

  test("GET /healthz is 503 when an enabled listener is not up") {
    withListeners(yaml = LoopbackYaml) { (listeners, ports) =>
      listeners.stopPlain()
      httpStatus(port = ports.tls, path = Health) shouldBe 503
    }
  }

  private def withListeners[A](yaml: String)(body: (RelayListeners, ListenerPorts) => A): A =
    RelayDesign.of(config = load(yaml = yaml)).withSession { session =>
      val listeners = session.build[RelayListeners]
      val ports     = listeners.ports.getOrElse(throw AssertionError("the listeners did not start"))
      body(listeners, ports)
    }

  private def awaitPorts(out: ByteArrayOutputStream): (Int, Int) =
    val deadline = System.nanoTime() + 15_000_000_000L
    while runningLine.findFirstMatchIn(out.toString(UTF_8)).isEmpty && System.nanoTime() < deadline do
      Thread.sleep(10)
    runningLine.findFirstMatchIn(out.toString(UTF_8)) match
      case Some(runningLine(plain, tls)) => (plain.toInt, tls.toInt)
      case _                             => throw AssertionError(s"the relay did not start: ${out.toString(UTF_8)}")

  /** A plain GET, so the health route is not asked to upgrade. */
  private def httpStatus(port: Int, path: String): Int =
    httpStatus(port = port, path = path, headers = Seq.empty)

  private def httpStatus(port: Int, path: String, headers: Seq[(String, String)]): Int =
    Using.resource(Socket()) { socket =>
      socket.connect(InetSocketAddress("127.0.0.1", port), DrainHealthTest.HttpTimeoutMillis)
      socket.setSoTimeout(DrainHealthTest.HttpTimeoutMillis)
      val extra = headers.map((name, value) => s"$name: $value\r\n").mkString
      val head  = s"GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n$extra\r\n"
      socket.getOutputStream.write(head.getBytes(ISO_8859_1))
      socket.getOutputStream.flush()
      val line = Iterator
        .continually(socket.getInputStream.read())
        .takeWhile(byte => byte >= 0 && byte != '\n')
        .map(_.toChar)
        .mkString
      line.split(' ').lift(1).map(_.trim).getOrElse(throw AssertionError(s"no status line: $line")).toInt
    }

object DrainHealthTest:
  private val HttpTimeoutMillis = 2000
