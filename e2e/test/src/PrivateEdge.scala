package com.worxbend.obsctl.e2e

import java.nio.file.{Files, Path}
import java.time.Duration
import org.testcontainers.containers.{BindMode, GenericContainer}
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import scala.util.Try
import scala.util.control.NonFatal

/** Relay process in Caddy's network namespace, bound to `127.0.0.1` there.
  *
  * Class files are `-release:25`, so the local `eclipse-temurin:25-jre` image can run the relay the suite just built.
  * Docker publishes none of its ports. A caller that can route to the namespace's bridge address still cannot open a
  * listener that is bound only to loopback inside the namespace.
  */
object PrivateEdge:
  val RelayTlsPort: Int   = 8443
  val RelayPlainPort: Int = 8455
  val EdgeTlsPort: Int    = 443
  val EdgePlainPort: Int  = 4455

  private val StartupTimeout = Duration.ofSeconds(90)

  final class Process(container: RelayContainer) extends AutoCloseable:
    def logs: String =
      try Option(container.getLogs).getOrElse("")
      catch case NonFatal(error) => Option(error.getMessage).getOrElse(error.getClass.getSimpleName)

    def close(): Unit =
      try container.stop()
      catch case NonFatal(_) => ()

  def start(configFile: Path, networkMode: String): Either[String, Process] =
    writeArguments(configFile = configFile).flatMap { arguments =>
      val container = prepared(configFile = configFile, arguments = arguments, networkMode = networkMode)
      try
        container.start()
        Right(new Process(container))
      catch
        case NonFatal(error) =>
          val logs   = dump(container = container)
          val _      = Try(container.stop())
          val detail = Option(error.getMessage).filterNot(_.isBlank).getOrElse(error.getClass.getSimpleName)
          Left(s"the relay did not start: $detail\n$logs")
    }

  private def prepared(configFile: Path, arguments: Path, networkMode: String): RelayContainer =
    mountClasspath(container =
      RelayContainer()
        .withNetworkMode(networkMode)
        .withCommand("java", s"@$arguments")
        .withFileSystemBind(configFile.getParent.toString, configFile.getParent.toString, BindMode.READ_ONLY)
        .waitingFor(Wait.forLogMessage(".*obsctl-relay is running.*", 1).withStartupTimeout(StartupTimeout))
    )

  private def mountClasspath(container: RelayContainer): RelayContainer =
    mounts().foldLeft(container) { (current, path) =>
      current.withFileSystemBind(path.toString, path.toString, BindMode.READ_ONLY)
    }

  /** One mount for the coursier cache, plus each directory of classes on the test classpath. */
  private def mounts(): Vector[Path] =
    val cache   = Path.of(sys.props("user.home"), ".cache", "coursier")
    val entries = sys.props("java.class.path").split(java.io.File.pathSeparator).filter(_.nonEmpty)
    entries
      .map(Path.of(_).toAbsolutePath.normalize)
      .map { entry =>
        if entry.startsWith(cache) then cache
        else if Files.isDirectory(entry) then entry
        else entry.getParent
      }
      .distinct
      .toVector

  private def writeArguments(configFile: Path): Either[String, Path] =
    sys.props.get("java.class.path").filter(_.nonEmpty).toRight("the test JVM has no classpath").map { classpath =>
      val file = configFile.getParent.resolve("jvm.args")
      val text =
        s"-cp\n$classpath\ncom.worxbend.obsctl.relay.Main\nrun\n--config\n${configFile.toAbsolutePath.normalize}\n"
      val _ = Files.writeString(file, text)
      file
    }

  private def dump(container: RelayContainer): String =
    val logs =
      try container.getLogs
      catch case NonFatal(error) => Option(error.getMessage).getOrElse(error.getClass.getSimpleName)
    val tail = Option(logs).getOrElse("")
    if tail.length > 4000 then tail.takeRight(4000) else tail

final private class RelayContainer
    extends GenericContainer[RelayContainer](DockerImageName.parse("eclipse-temurin:25-jre"))
