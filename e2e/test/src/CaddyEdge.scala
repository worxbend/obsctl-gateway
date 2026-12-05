package com.worxbend.obsctl.e2e

import java.nio.file.Path
import java.time.Duration
import org.testcontainers.containers.{BindMode, GenericContainer}
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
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
