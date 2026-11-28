package com.worxbend.obsctl.spikes.t06

import java.io.IOException
import java.net.{InetSocketAddress, ServerSocket, Socket}
import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.UUID
import scala.util.Using

/** A Caddy container on the host network running the Caddyfile of question (d):
  * the plain door and the TLS door, forwarding to the two relay stand-ins on
  * loopback. The container mounts the certificate directory, not the files, so
  * that a file replaced by rename is visible inside it.
  */
final class CaddyEdge private (
    private val containerName: String,
    private val certificates: Path,
    val plainPort: Int,
    val tlsPort: Int
):
  /** Replaces `relay.crt` and `relay.key` the way a rotation script would: copy
    * next to them, then rename.
    */
  def replaceRelayCertificate(next: KeyPairFiles): Unit =
    replaceAtomically(
      source = next.certificate,
      target = certificates.resolve("relay.crt")
    )
    replaceAtomically(
      source = next.key,
      target = certificates.resolve("relay.key")
    )

  /** Sends SIGUSR1 and waits until Caddy logs that the reload finished. */
  def reload(): String =
    val reloadsBefore = completedReloads()
    val _ =
      Commands.run(Seq("docker", "kill", "--signal", "USR1", containerName))
    val deadline = System.currentTimeMillis() + CaddyEdge.DeadlineMillis
    while completedReloads() == reloadsBefore do
      if System.currentTimeMillis() > deadline then
        throw IllegalStateException(
          s"Caddy logged no completed reload within ${CaddyEdge.DeadlineMillis} ms"
        )
      Thread.sleep(CaddyEdge.PollIntervalMillis)
    logs().linesIterator.filter(_.contains(CaddyEdge.ReloadedMarker)).toSeq.last

  def stop(): Unit =
    val _ = Commands.run(Seq("docker", "rm", "--force", containerName))

  private def completedReloads(): Int =
    logs().linesIterator.count(_.contains(CaddyEdge.ReloadedMarker))

  private def logs(): String =
    Commands.run(Seq("docker", "logs", containerName))

  private def replaceAtomically(source: Path, target: Path): Unit =
    val staged = target.resolveSibling(s".${target.getFileName}.next")
    val _ = Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING)
    val _ = Files.move(
      staged,
      target,
      StandardCopyOption.ATOMIC_MOVE,
      StandardCopyOption.REPLACE_EXISTING
    )

object CaddyEdge:
  val Image = "caddy:2.11.9-alpine"
  private val ReloadedMarker = "successfully reloaded config from file"
  private val DeadlineMillis = 20000L
  private val PollIntervalMillis = 100L

  def start(
      workDirectory: Path,
      initial: KeyPairFiles,
      plainUpstream: Int,
      tlsUpstream: Int
  ): CaddyEdge =
    val caddyfile = workDirectory.resolve("Caddyfile")
    Using.resource(getClass.getResourceAsStream("/Caddyfile"))(stream =>
      val _ = Files.copy(stream, caddyfile, StandardCopyOption.REPLACE_EXISTING)
    )
    val edge = CaddyEdge(
      containerName = s"obsctl-t06-${UUID.randomUUID()}",
      certificates = Files.createDirectory(workDirectory.resolve("certs")),
      plainPort = freePort(),
      tlsPort = freePort()
    )
    edge.replaceRelayCertificate(initial)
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
          s"PLAIN_PORT=${edge.plainPort}",
          "--env",
          s"TLS_PORT=${edge.tlsPort}"
        ) ++
        Seq(
          "--env",
          s"RELAY_PLAIN=127.0.0.1:$plainUpstream",
          "--env",
          s"RELAY_TLS=127.0.0.1:$tlsUpstream"
        ) ++
        Seq(
          "--volume",
          s"${edge.certificates}:/certs:ro",
          "--volume",
          s"$caddyfile:/etc/caddy/Caddyfile:ro"
        ) ++
        Seq(Image)
    )
    try
      awaitListening(port = edge.plainPort)
      awaitListening(port = edge.tlsPort)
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
    val deadline = System.currentTimeMillis() + DeadlineMillis
    while !accepts(port = port) do
      if System.currentTimeMillis() > deadline then
        throw IllegalStateException(
          s"Caddy did not listen on $port within $DeadlineMillis ms"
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
