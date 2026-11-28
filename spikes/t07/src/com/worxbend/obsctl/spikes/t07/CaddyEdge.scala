package com.worxbend.obsctl.spikes.t07

import java.io.IOException
import java.net.{InetSocketAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.UUID
import scala.util.Using

/** A Caddy container on the host network with two TLS sites that require a
  * client certificate: port A presents relay certificate A, port B relay
  * certificate B. Both forward to the header report server on loopback.
  */
final class CaddyEdge private (
    private val containerName: String,
    val portA: Int,
    val portB: Int
):
  private def logs(): String =
    Commands.run(Seq("docker", "logs", containerName))

  def stop(): Unit =
    val _ = Commands.run(Seq("docker", "rm", "--force", containerName))

object CaddyEdge:
  val Image = "caddy:2.11.9-alpine"
  private val StartupDeadlineMillis = 20000L
  private val PollIntervalMillis = 200L

  // The T0.3 Caddyfile without change. Kept in the source, not as a classpath resource, so that the native image
  // needs no resource configuration for a file only the spike harness uses.
  private val Caddyfile =
    """{
      |	admin off
      |	auto_https off
      |	servers {
      |		# Clients dial an IP address and send no SNI, so the strict SNI-Host check would answer 421.
      |		# Safe here: every site on these listeners requires a client certificate.
      |		strict_sni_host insecure_off
      |	}
      |}
      |
      |https://:{$PORT_A} {
      |	tls /certs/relay-a.crt /certs/relay-a.key {
      |		client_auth {
      |			mode require
      |		}
      |	}
      |	reverse_proxy 127.0.0.1:{$UPSTREAM_PORT} {
      |		header_up X-Obsctl-Client-Cert "sha256:{http.request.tls.client.fingerprint}"
      |	}
      |}
      |
      |https://:{$PORT_B} {
      |	tls /certs/relay-b.crt /certs/relay-b.key {
      |		client_auth {
      |			mode require
      |		}
      |	}
      |	reverse_proxy 127.0.0.1:{$UPSTREAM_PORT} {
      |		header_up X-Obsctl-Client-Cert "sha256:{http.request.tls.client.fingerprint}"
      |	}
      |}
      |""".stripMargin

  /** Expects `relay-a.crt`, `relay-a.key`, `relay-b.crt` and `relay-b.key` in
    * the work directory, which the container mounts read-only at `/certs`.
    */
  def start(workDirectory: Path, upstreamPort: Int): CaddyEdge =
    val caddyfile = Files.writeString(
      workDirectory.resolve("Caddyfile"),
      Caddyfile,
      StandardCharsets.UTF_8
    )
    val edge = CaddyEdge(
      containerName = s"obsctl-t07-${UUID.randomUUID()}",
      portA = freePort(),
      portB = freePort()
    )
    val _ = Commands.run(
      Seq(
        "docker",
        "run",
        "--detach",
        "--name",
        edge.containerName,
        "--network",
        "host"
      ) ++
        Seq(
          "--env",
          s"PORT_A=${edge.portA}",
          "--env",
          s"PORT_B=${edge.portB}"
        ) ++
        Seq("--env", s"UPSTREAM_PORT=$upstreamPort") ++
        Seq(
          "--volume",
          s"$workDirectory:/certs:ro",
          "--volume",
          s"$caddyfile:/etc/caddy/Caddyfile:ro"
        ) ++
        Seq(Image)
    )
    try
      awaitListening(port = edge.portA)
      awaitListening(port = edge.portB)
      edge
    catch
      case e: IllegalStateException =>
        val logs = edge.logs()
        edge.stop()
        throw IllegalStateException(s"${e.getMessage}\n$logs", e)

  // A port the kernel just handed out; another process could take it before Caddy binds, which the startup wait
  // would then report.
  private def freePort(): Int = Using.resource(ServerSocket(0))(_.getLocalPort)

  private def awaitListening(port: Int): Unit =
    val deadline = System.currentTimeMillis() + StartupDeadlineMillis
    while !accepts(port = port) do
      if System.currentTimeMillis() > deadline then
        throw IllegalStateException(
          s"Caddy did not listen on $port within $StartupDeadlineMillis ms"
        )
      Thread.sleep(PollIntervalMillis)

  private def accepts(port: Int): Boolean =
    try
      Using.resource(Socket())(
        _.connect(
          InetSocketAddress("127.0.0.1", port),
          PollIntervalMillis.toInt
        )
      )
      true
    catch case _: IOException => false
