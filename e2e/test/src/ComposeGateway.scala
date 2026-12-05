package com.worxbend.obsctl.e2e

import com.worxbend.obsctl.kernel.StopSignal
import com.worxbend.obsctl.relay.Main as RelayMain
import java.io.{ByteArrayOutputStream, PrintStream}
import java.net.ServerSocket
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import scala.annotation.tailrec
import scala.util.control.NonFatal

/** One Compose project for the rotation tests. It is not the stack named by `OBSCTL_STACK_ADDRESS`. */
object ComposeGateway:
  val Image: String = "obsctl-relay:local"

  private val DialHost               = "127.0.0.1"
  private val BindHost               = "0.0.0.0"
  private val UpTimeoutSeconds       = 200L
  private val DownTimeoutSeconds     = 40L
  private val InspectTimeoutSeconds  = 10L
  private val RotationTimeoutSeconds = 150L

  /** Long enough that an unidentified socket survives until the rotation script sends SIGUSR1. */
  private val IdleMillis = 120000

  final case class Stack(
    project:              String,
    host:                 String,
    tlsPort:              Int,
    plainPort:            Int,
    configDirectory:      Path,
    certificateDirectory: Path,
    root:                 Path,
  )

  final case class CommandResult(exitCode: Int, stdout: String, stderr: String)

  def imagePresent(): Boolean =
    try
      val process  = ProcessBuilder("docker", "image", "inspect", "--format", "{{.Id}}", Image).start()
      val finished = process.waitFor(InspectTimeoutSeconds, TimeUnit.SECONDS)
      if finished then process.exitValue() == 0
      else
        process.destroyForcibly(): Unit
        false
    catch case NonFatal(_) => false

  def start(material: StackFiles.Material): Either[String, Stack] =
    checked(material = material).flatMap { _ =>
      val stack = layout(material = material)
      bringUp(stack = stack).left.map { problem =>
        release(stack = stack)
        problem
      }
    }

  def stop(stack: Stack): Unit = release(stack = stack)

  def rotate(stack: Stack): Either[String, CommandResult] =
    StackFiles.find(relative = Path.of("deploy", "rotate-gateway-cert.sh")).flatMap { script =>
      run(
        command        = Seq(script.toString, DialHost),
        extra          = composeEnvironment(stack = stack) + ("OBSCTL_COMPOSE_PROJECT" -> stack.project),
        timeoutSeconds = RotationTimeoutSeconds,
      )
    }

  def reloadCount(stack: Stack): Either[String, Int] =
    run(
      command        = compose(stack = stack, "logs", "--no-color", "edge"),
      extra          = composeEnvironment(stack = stack),
      timeoutSeconds = 30L,
    )
      .map { result =>
        result.stdout.split('\n').count(_.contains("successfully reloaded config from file"))
      }

  private def checked(material: StackFiles.Material): Either[String, Unit] =
    val directory = Files.createTempDirectory("obsctl-compose-check")
    try
      val file = writeRelay(directory = directory, material = material)
      writePassword(directory = directory)
      val out  = ByteArrayOutputStream()
      val err  = ByteArrayOutputStream()
      val code = RelayMain.run(
        args        = Seq("check", "--config", file.toString),
        environment = Map.empty,
        out         = PrintStream(out, true, UTF_8),
        err         = PrintStream(err, true, UTF_8),
        stop        = StopSignal(),
      )
      if code == 0 then Right(())
      else Left(redact(text = err.toString(UTF_8)).take(500))
    finally StackFiles.deleteTree(directory = directory)

  private def layout(material: StackFiles.Material): Stack =
    val root       = Files.createTempDirectory("obsctl-compose")
    val config     = Files.createDirectories(root.resolve("config"))
    val certs      = Files.createDirectories(root.resolve("certs"))
    val _          = writeRelay(directory = config, material = material)
    writePassword(directory     = config)
    writeCertificates(directory = certs, material = material)
    val tls        = freePort()
    Stack(
      project              = s"obsctl-rot-${System.nanoTime()}",
      host                 = DialHost,
      tlsPort              = tls,
      plainPort            = distinctPort(taken = tls),
      configDirectory      = config,
      certificateDirectory = certs,
      root                 = root,
    )

  private def writeRelay(directory: Path, material: StackFiles.Material): Path =
    Files.writeString(directory.resolve("relay.yml"), relayYaml(material = material))

  private def relayYaml(material: StackFiles.Material): String =
    s"""listen:
       |  host: "$BindHost"
       |  plain: { port: ${PrivateEdge.RelayPlainPort}, enabled: true }
       |  tls:   { port: ${PrivateEdge.RelayTlsPort} }
       |password_file: gateway_password
       |gateway_certificates: [ "${material.relayFingerprint.canonical}" ]
       |agent:
       |  certificates: [ "${material.agentFingerprint.canonical}" ]
       |clients:
       |  - name: client-a
       |    certificates: [ "${material.clientFingerprint.canonical}" ]
       |limits:
       |  identify_timeout_ms: $IdleMillis
       |  ping_interval_ms: $IdleMillis
       |""".stripMargin

  private def writePassword(directory: Path): Unit =
    val file = directory.resolve("gateway_password")
    val _    = Files.writeString(file, s"${StackFiles.GatewayPassword}\n")
    ownerOnly(path = file)

  private def writeCertificates(directory: Path, material: StackFiles.Material): Unit =
    val certificate = directory.resolve("relay.crt")
    val key         = directory.resolve("relay.key")
    val _           = Files.copy(material.relayCertificate, certificate)
    val copied      = Files.copy(material.relayKey, key)
    worldReadable(path = certificate)
    ownerOnly(path     = copied)

  private def bringUp(stack: Stack): Either[String, Stack] =
    run(
      command        = compose(stack = stack, "up", "-d", "--wait", "--wait-timeout", "180"),
      extra          = composeEnvironment(stack = stack),
      timeoutSeconds = UpTimeoutSeconds,
    ).flatMap { result =>
      if result.exitCode != 0 then Left(redact(text = result.stderr + result.stdout).take(800))
      else published(stack = stack)
    }

  private def published(stack: Stack): Either[String, Stack] =
    edgePort(stack = stack, containerPort = PrivateEdge.EdgeTlsPort).flatMap { _ =>
      edgePort(stack = stack, containerPort = PrivateEdge.EdgePlainPort).flatMap { _ =>
        hiddenPort(stack = stack, containerPort = PrivateEdge.RelayTlsPort).flatMap { _ =>
          hiddenPort(stack = stack, containerPort = PrivateEdge.RelayPlainPort).map(_ => stack)
        }
      }
    }

  private def edgePort(stack: Stack, containerPort: Int): Either[String, Unit] =
    portQuery(stack = stack, service = "edge", containerPort = containerPort).flatMap { result =>
      if result.exitCode == 0 && result.stdout.contains(":") then Right(())
      else Left(s"edge port $containerPort is not published")
    }

  private def hiddenPort(stack: Stack, containerPort: Int): Either[String, Unit] =
    portQuery(stack = stack, service = "relay", containerPort = containerPort).flatMap { result =>
      if result.exitCode == 0 then Left(s"relay port $containerPort is published")
      else Right(())
    }

  private def portQuery(stack: Stack, service: String, containerPort: Int): Either[String, CommandResult] =
    run(
      command        = compose(stack = stack, "port", service, containerPort.toString),
      extra          = composeEnvironment(stack = stack),
      timeoutSeconds = InspectTimeoutSeconds,
    )

  private def release(stack: Stack): Unit =
    val _ = run(
      command        = compose(stack = stack, "down", "--timeout", "20"),
      extra          = composeEnvironment(stack = stack),
      timeoutSeconds = DownTimeoutSeconds,
    )
    StackFiles.deleteTree(directory = stack.root)

  private def compose(stack: Stack, args: String*): Seq[String] =
    val file =
      StackFiles.find(relative = Path.of("deploy", "compose.yaml")).fold(problem => sys.error(problem), identity)
    Seq(
      "docker",
      "compose",
      "--file",
      file.toString,
      "--project-directory",
      file.getParent.toString,
      "--project-name",
      stack.project,
    ) ++ args

  /** The relay must be the uid that owns the mounts. The image user is not that uid on every host. */
  private def composeEnvironment(stack: Stack): Map[String, String] =
    Map(
      "OBSCTL_CONFIG_DIR"      -> stack.configDirectory.toString,
      "OBSCTL_CERTS_DIR"       -> stack.certificateDirectory.toString,
      "OBSCTL_EDGE_TLS_PORT"   -> stack.tlsPort.toString,
      "OBSCTL_EDGE_PLAIN_PORT" -> stack.plainPort.toString,
      "OBSCTL_RELAY_IMAGE"     -> Image,
      "OBSCTL_RELAY_UID"       -> posixId(argument = "-u"),
      "OBSCTL_RELAY_GID"       -> posixId(argument = "-g"),
    )

  private def posixId(argument: String): String =
    val stdout  = Files.createTempFile("obsctl-id", ".txt")
    val builder = ProcessBuilder("id", argument)
    builder.redirectOutput(stdout.toFile)
    builder.redirectError(ProcessBuilder.Redirect.DISCARD)
    try
      val process  = builder.start()
      val finished = process.waitFor(5, TimeUnit.SECONDS)
      if !finished then
        process.destroyForcibly(): Unit
        sys.error(s"id $argument timed out")
      if process.exitValue() != 0 then sys.error(s"id $argument failed")
      val value = Files.readString(stdout).trim
      if !value.matches("^[0-9]+$") then sys.error(s"id $argument did not print a numeric id")
      value
    finally Files.deleteIfExists(stdout): Unit

  private def run(
    command:        Seq[String],
    extra:          Map[String, String],
    timeoutSeconds: Long,
  ): Either[String, CommandResult] =
    val stdout  = Files.createTempFile("obsctl-compose-out", ".txt")
    val stderr  = Files.createTempFile("obsctl-compose-err", ".txt")
    val builder = ProcessBuilder(command*)
    extra.foreach { (key, value) => builder.environment().put(key, value): Unit }
    builder.redirectOutput(stdout.toFile)
    builder.redirectError(stderr.toFile)
    try
      val process  = builder.start()
      val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
      if !finished then
        process.destroy()
        if !process.waitFor(5, TimeUnit.SECONDS) then process.destroyForcibly().waitFor(5, TimeUnit.SECONDS): Unit
        Left(s"${command.headOption.getOrElse("command")} timed out after $timeoutSeconds seconds")
      else
        Right(CommandResult(
          exitCode = process.exitValue(),
          stdout   = Files.readString(stdout),
          stderr   = Files.readString(stderr),
        ))
    catch
      case NonFatal(error) =>
        Left(s"${command.headOption.getOrElse("command")} failed to start: ${error.getClass.getSimpleName}")
    finally
      Files.deleteIfExists(stdout): Unit
      Files.deleteIfExists(stderr): Unit

  private def redact(text: String): String =
    text.replace(StackFiles.GatewayPassword, "[redacted]")

  private def ownerOnly(path: Path): Unit =
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------")): Unit

  private def worldReadable(path: Path): Unit =
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--")): Unit

  private def freePort(): Int =
    val socket = new ServerSocket(0)
    try socket.getLocalPort
    finally socket.close()

  @tailrec
  private def distinctPort(taken: Int): Int =
    val candidate = freePort()
    if candidate != taken then candidate else distinctPort(taken = taken)
