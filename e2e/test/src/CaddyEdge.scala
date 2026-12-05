package com.worxbend.obsctl.e2e

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.time.Duration
import org.testcontainers.containers.{BindMode, GenericContainer}
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import scala.annotation.tailrec
import scala.util.Try
import scala.util.control.NonFatal

/** What Caddy binds inside its namespace, and which loopback relay ports it proxies to. */
final case class EdgeLaunch(
  image:          String,
  caddyfile:      Path,
  certificates:   Path,
  plainPort:      Int,
  tlsPort:        Int,
  relayPlainPort: Int,
  relayTlsPort:   Int,
)

/** Caddy from `deploy/caddy`. Docker publishes only `plainPort` and `tlsPort`.
  *
  * The relay shares this container's network namespace and binds `127.0.0.1`, which this process can dial and a
  * caller on the host's route to the container address cannot.
  */
final class CaddyEdge private (container: CaddyContainer, launch: EdgeLaunch) extends AutoCloseable:
  def containerId: String = container.getContainerId

  def hostPlainPort: Int = container.getMappedPort(launch.plainPort)

  def hostTlsPort: Int = container.getMappedPort(launch.tlsPort)

  /** Stdout and stderr of the edge, unredacted, for the stack log scan. */
  def capturedLogs: String =
    try Option(container.getLogs).getOrElse("")
    catch case NonFatal(error) => Option(error.getMessage).getOrElse(error.getClass.getSimpleName)

  /** `SIGUSR1` with the admin API off. The Caddyfile is unchanged; certificate files are what a reload picks up. */
  def reload(): Either[String, String] =
    val seen = CaddyEdge.reloadCount(logs = capturedLogs)
    signalReload().flatMap { _ =>
      awaitReload(seen = seen, deadlineMillis = System.currentTimeMillis() + CaddyEdge.ReloadTimeout.toMillis)
    }

  private def signalReload(): Either[String, Unit] =
    val command = ProcessBuilder("docker", "kill", "--signal", "USR1", containerId)
    command.redirectErrorStream(true)
    try
      val process = command.start()
      val text    = String(process.getInputStream.readAllBytes(), UTF_8)
      val code    = process.waitFor()
      if code == 0 then Right(())
      else Left(s"the edge did not accept SIGUSR1 ($code): ${CaddyEdge.redact(logs = text.take(500))}")
    catch case NonFatal(error) => Left(s"the edge did not accept SIGUSR1: ${error.getClass.getSimpleName}")

  @tailrec
  private def awaitReload(seen: Int, deadlineMillis: Long): Either[String, String] =
    val logs = capturedLogs
    if CaddyEdge.reloadCount(logs = logs) > seen then CaddyEdge.reloadLine(logs = logs)
    else if System.currentTimeMillis() > deadlineMillis then
      Left(s"the edge did not reload on SIGUSR1\n${CaddyEdge.redact(logs = logs.takeRight(1500))}")
    else
      Thread.sleep(CaddyEdge.ReloadPoll.toMillis)
      awaitReload(seen = seen, deadlineMillis = deadlineMillis)

  /** Address of this namespace on the Docker bridge. The relay does not listen here. */
  def externalAddress: Either[String, String] =
    val settings = container.getContainerInfo.getNetworkSettings
    val found    = Vector.newBuilder[String]
    Option(settings.getNetworks).foreach { networks =>
      val values = networks.values.iterator
      while values.hasNext do
        Option(values.next.getIpAddress).filter(_.nonEmpty).foreach(ip => found.addOne(ip): Unit)
    }
    found.result().find(_ != "127.0.0.1").toRight("Caddy has no bridge address")

  def close(): Unit =
    try container.stop()
    catch case NonFatal(_) => ()

object CaddyEdge:
  private val StartupTimeout = Duration.ofSeconds(60)
  private val ReloadTimeout  = Duration.ofSeconds(15)
  private val ReloadPoll     = Duration.ofMillis(50)
  private val Reloaded       = "successfully reloaded config from file"

  def start(launch: EdgeLaunch): Either[String, CaddyEdge] =
    val container = prepared(launch = launch)
    try
      container.start()
      Right(new CaddyEdge(container, launch))
    catch
      case NonFatal(error) =>
        val logs = dump(container = container)
        Try(container.stop()): Unit
        val detail = Option(error.getMessage).filterNot(_.isBlank).getOrElse(error.getClass.getSimpleName)
        Left(s"Caddy did not start: $detail\n$logs")

  private def prepared(launch: EdgeLaunch): CaddyContainer =
    CaddyContainer(image = launch.image)
      .withExposedPorts(Integer.valueOf(launch.plainPort), Integer.valueOf(launch.tlsPort))
      .withFileSystemBind(launch.certificates.toString, "/certs", BindMode.READ_ONLY)
      .withFileSystemBind(launch.caddyfile.toString, "/etc/caddy/Caddyfile", BindMode.READ_ONLY)
      .withEnv("PLAIN_PORT", launch.plainPort.toString)
      .withEnv("TLS_PORT", launch.tlsPort.toString)
      .withEnv("RELAY_PLAIN", s"127.0.0.1:${launch.relayPlainPort}")
      .withEnv("RELAY_TLS", s"127.0.0.1:${launch.relayTlsPort}")
      .waitingFor(Wait.forLogMessage(".*server running.*", 1).withStartupTimeout(StartupTimeout))

  private def reloadLine(logs: String): Either[String, String] =
    logs.split('\n').findLast(_.contains(Reloaded)).toRight("the reload line disappeared")

  private def reloadCount(logs: String): Int =
    logs.split('\n').count(_.contains(Reloaded))

  private def dump(container: CaddyContainer): String =
    val logs =
      try container.getLogs
      catch case NonFatal(error) => Option(error.getMessage).getOrElse(error.getClass.getSimpleName)
    redact(logs = Option(logs).getOrElse(""))

  /** A startup failure quotes the log. A private key must not travel with it. */
  private def redact(logs: String): String =
    val tail = if logs.length > 4000 then logs.takeRight(4000) else logs
    tail.replaceAll("(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----", "[redacted key]")

final private class CaddyContainer(image: String)
    extends GenericContainer[CaddyContainer](DockerImageName.parse(image))
