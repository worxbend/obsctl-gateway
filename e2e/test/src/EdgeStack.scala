package com.worxbend.obsctl.e2e

import com.worxbend.obsctl.agent.AgentDesign
import com.worxbend.obsctl.agent.adapter.{AgentConfigReader, TlsGatewayDialer}
import com.worxbend.obsctl.agent.application.RelayControl
import com.worxbend.obsctl.agent.domain.AgentConfig
import com.worxbend.obsctl.kernel.{CertificateFingerprint, Sensitive}
import com.worxbend.obsctl.relay.adapter.RelayConfigReader
import com.worxbend.obsctl.testkit.{FakeObsServer, FakeObsSettings}
import java.net.{InetAddress, ServerSocket}
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.security.SecureRandom
import scala.annotation.tailrec
import scala.util.Using
import wvlet.uni.design.Design

/** Caddy in front of the real relay and agent, or an edge named by `OBSCTL_STACK_ADDRESS`.
  *
  * One stack at a time: the agent's pin supplier is process-wide, and the first identity installed is the one every
  * later agent presents. Tests that must refuse the relay pin run only on a stack whose pin set is the stranger.
  */
object EdgeStack:
  enum Pin:
    case Registered
    case Unregistered

  /** The local edge this process started. Absent when the fixture dials `OBSCTL_STACK_ADDRESS`. */
  final class Control(paths: Control.Paths, edge: CaddyEdge, relay: PrivateEdge.Process):
    def configFile: Path = paths.configFile

    def agentDirectory: Path = paths.agentDirectory

    def certificates: Path = paths.certificates

    def reload(): Either[String, String] = edge.reload()

    def relayLog: String = relay.logs

    def edgeLog: String = edge.capturedLogs

  object Control:
    final case class Paths(configFile: Path, agentDirectory: Path, certificates: Path)

  final case class Fixture(
    host:         String,
    tlsPort:      Int,
    plainPort:    Option[Int],
    relayHost:    Option[String],
    relayTlsPort: Option[Int],
    password:     Sensitive[String],
    material:     StackFiles.Material,
    fake:         Option[FakeObsServer],
    agentRefusal: Option[String],
    control:      Option[Control],
  ):
    def tlsUrl: String = s"wss://$host:$tlsPort"

    def plainUrl: Option[String] = plainPort.map(port => s"ws://$host:$port")

  private val gate                 = new Object
  private val ListenHost           = "127.0.0.1"
  private val WelcomeTimeoutMillis = 15000L
  private val PollMillis           = 10L

  def run[A](plainEnabled: Boolean, pin: Pin)(body: Fixture => A): Either[String, A] =
    gate.synchronized {
      EdgeAddress.from(environment = sys.env).flatMap {
        case Some(address) => addressed(address = address, pin = pin)(body)
        case None          => local(plainEnabled = plainEnabled, pin = pin)(body)
      }
    }

  /** Starts this process's edge even when `OBSCTL_STACK_ADDRESS` names another one.
    *
    * Rotation rewrites certificate files and sends `SIGUSR1`. That is this edge's, not a stack the test did not start.
    */
  def runLocal[A](plainEnabled: Boolean)(body: Fixture => A): Either[String, A] =
    gate.synchronized {
      local(plainEnabled = plainEnabled, pin = Pin.Registered)(body)
    }

  /** An agent this process attached to an edge it did not start. No passwords. */
  final case class Attached(
    host:           String,
    tlsPort:        Int,
    agentDirectory: Path,
    material:       StackFiles.Material,
  )

  /** Holds the process-wide TLS gate until `body` returns. The agent reconnects inside that window. */
  def withAttached[A](address: EdgeAddress)(body: Attached => A): Either[String, A] =
    gate.synchronized {
      StackFiles.load().flatMap { material =>
        val directory = Files.createTempDirectory("obsctl-attached")
        val fake      = FakeObsServer.start(settings =
          FakeObsSettings.withPassword(password = Sensitive(StackFiles.ObsPassword))
        )
        try
          attach(address = address, material = material, directory = directory, obsUrl = fake.url)(body)
        finally
          fake.close()
          StackFiles.deleteTree(directory = directory)
      }
    }

  private def local[A](plainEnabled: Boolean, pin: Pin)(body: Fixture => A): Either[String, A] =
    StackFiles.load().flatMap { material =>
      val directory = Files.createTempDirectory("obsctl-edge")
      val fake      = FakeObsServer.start(settings =
        FakeObsSettings.withPassword(password = Sensitive(StackFiles.ObsPassword))
      )
      try
        relayThen(
          material     = material,
          directory    = directory,
          fake         = fake,
          plainEnabled = plainEnabled,
          pin          = pin,
        )(body)
      finally
        fake.close()
        StackFiles.deleteTree(directory = directory)
    }

  private def relayThen[A](
    material:     StackFiles.Material,
    directory:    Path,
    fake:         FakeObsServer,
    plainEnabled: Boolean,
    pin:          Pin,
  )(body: Fixture => A): Either[String, A] =
    writeRelay(directory = directory, material = material, plainEnabled = plainEnabled).flatMap { configFile =>
      StackFiles.stage(material = material).flatMap { staged =>
        Using.resource(staged) { held =>
          CaddyEdge.start(launch =
            EdgeLaunch(
              image          = material.image,
              caddyfile      = material.caddyfile,
              certificates   = held.directory,
              plainPort      = PrivateEdge.EdgePlainPort,
              tlsPort        = PrivateEdge.EdgeTlsPort,
              relayPlainPort = PrivateEdge.RelayPlainPort,
              relayTlsPort   = PrivateEdge.RelayTlsPort,
            )
          ).flatMap { edge =>
            Using.resource(edge) { running =>
              running.externalAddress.flatMap { relayHost =>
                PrivateEdge.start(configFile = configFile, networkMode = s"container:${running.containerId}").flatMap {
                  relay =>
                    Using.resource(relay) { runningRelay =>
                      val stack = Control(
                        paths = Control.Paths(
                          configFile     = configFile,
                          agentDirectory = directory,
                          certificates   = held.directory,
                        ),
                        edge  = running,
                        relay = runningRelay,
                      )
                      serveAgent(
                        directory = directory,
                        material  = material,
                        fake      = fake,
                        edge      = running,
                        relayHost = relayHost,
                        pin       = pin,
                        obsUrl    = fake.url,
                        stack     = stack,
                      )(body)
                    }
                }
              }
            }
          }
        }
      }
    }

  private def serveAgent[A](
    directory: Path,
    material:  StackFiles.Material,
    fake:      FakeObsServer,
    edge:      CaddyEdge,
    relayHost: String,
    pin:       Pin,
    obsUrl:    String,
    stack:     Control,
  )(body: Fixture => A): Either[String, A] =
    val pinned = pin match
      case Pin.Registered   => material.relayFingerprint
      case Pin.Unregistered => material.strangerFingerprint
    writeAgent(
      directory   = directory,
      material    = material,
      gatewayHost = ListenHost,
      gatewayPort = edge.hostTlsPort,
      pin         = pinned,
      obsUrl      = obsUrl,
    ).flatMap { agentConfig =>
      openAgent(config = agentConfig).flatMap { design =>
        design.withSession { agentSession =>
          val control = agentSession.build[RelayControl]
          val fixture = Fixture(
            host         = ListenHost,
            tlsPort      = edge.hostTlsPort,
            plainPort    = Some(edge.hostPlainPort),
            relayHost    = Some(relayHost),
            relayTlsPort = Some(PrivateEdge.RelayTlsPort),
            password     = Sensitive(StackFiles.GatewayPassword),
            material     = material,
            fake         = Some(fake),
            agentRefusal = None,
            control      = Some(stack),
          )
          pin match
            case Pin.Registered   => welcomed(control = control).map(_ => body(fixture))
            case Pin.Unregistered =>
              Right(body(fixture.copy(agentRefusal = refusalOf(control = control))))
        }
      }
    }

  private def attach[A](address: EdgeAddress, material: StackFiles.Material, directory: Path, obsUrl: String)(
    body: Attached => A
  ): Either[String, A] =
    writeAgent(
      directory   = directory,
      material    = material,
      gatewayHost = address.host,
      gatewayPort = address.tlsPort,
      pin         = material.relayFingerprint,
      obsUrl      = obsUrl,
    ).flatMap { agentConfig =>
      openAgent(config = agentConfig).flatMap { design =>
        design.withSession { agentSession =>
          val control = agentSession.build[RelayControl]
          welcomed(control = control).map { _ =>
            body(Attached(
              host           = address.host,
              tlsPort        = address.tlsPort,
              agentDirectory = directory,
              material       = material,
            ))
          }
        }
      }
    }

  private def addressed[A](address: EdgeAddress, pin: Pin)(body: Fixture => A): Either[String, A] =
    StackFiles.load().flatMap { material =>
      gatewayPassword(environment = sys.env).flatMap { password =>
        pin match
          case Pin.Registered =>
            Right(body(remoteFixture(address = address, password = password, material = material, refusal = None)))
          case Pin.Unregistered =>
            refuseRemote(address = address, material = material, password = password)(body)
      }
    }

  /** The remote edge is someone else's relay. This agent only checks the pin, against an OBS port nothing listens on. */
  private def refuseRemote[A](address: EdgeAddress, material: StackFiles.Material, password: Sensitive[String])(
    body: Fixture => A
  ): Either[String, A] =
    val directory = Files.createTempDirectory("obsctl-edge-pin")
    val obsPort   = reservedPort()
    try
      writeAgent(
        directory   = directory,
        material    = material,
        gatewayHost = address.host,
        gatewayPort = address.tlsPort,
        pin         = material.strangerFingerprint,
        obsUrl      = s"ws://$ListenHost:$obsPort",
      ).flatMap { agentConfig =>
        openAgent(config = agentConfig).flatMap { design =>
          design.withSession { agentSession =>
            val refusal = refusalOf(control = agentSession.build[RelayControl])
            Right(body(remoteFixture(
              address  = address,
              password = password,
              material = material,
              refusal  = refusal,
            )))
          }
        }
      }
    finally StackFiles.deleteTree(directory = directory)

  private def remoteFixture(
    address:  EdgeAddress,
    password: Sensitive[String],
    material: StackFiles.Material,
    refusal:  Option[String],
  ): Fixture =
    Fixture(
      host         = address.host,
      tlsPort      = address.tlsPort,
      plainPort    = address.plainPort,
      relayHost    = None,
      relayTlsPort = None,
      password     = password,
      material     = material,
      fake         = None,
      agentRefusal = refusal,
      control      = None,
    )

  private def gatewayPassword(environment: Map[String, String]): Either[String, Sensitive[String]] =
    environment.get(LocalStack.GatewayPasswordVariable).filterNot(_.isBlank) match
      case Some(value) => Right(Sensitive(value))
      case None        => Left(s"${LocalStack.GatewayPasswordVariable} is not set")

  private def writeRelay(directory: Path, material: StackFiles.Material, plainEnabled: Boolean): Either[String, Path] =
    val password = directory.resolve("gateway_password")
    val _        = Files.writeString(password, s"${StackFiles.GatewayPassword}\n")
    ownerOnly(path = password)
    val file     =
      Files.writeString(directory.resolve("relay.yml"), relayYaml(material = material, plainEnabled = plainEnabled))
    RelayConfigReader(environment = Map.empty, random = SecureRandom())
      .read(file = file)
      .map(_ => file)
      .left
      .map(error => s"relay configuration: ${error.message}")

  private def relayYaml(material: StackFiles.Material, plainEnabled: Boolean): String =
    val enabled = if plainEnabled then "true" else "false"
    s"""listen:
       |  host: "$ListenHost"
       |  plain: { port: ${PrivateEdge.RelayPlainPort}, enabled: $enabled }
       |  tls:   { port: ${PrivateEdge.RelayTlsPort} }
       |password_file: gateway_password
       |gateway_certificates: [ "${material.relayFingerprint.canonical}" ]
       |agent:
       |  certificates: [ "${material.agentFingerprint.canonical}" ]
       |clients:
       |  - name: client-a
       |    certificates: [ "${material.clientFingerprint.canonical}" ]
       |""".stripMargin

  private def writeAgent(
    directory:   Path,
    material:    StackFiles.Material,
    gatewayHost: String,
    gatewayPort: Int,
    pin:         CertificateFingerprint,
    obsUrl:      String,
  ): Either[String, AgentConfig] =
    val password = directory.resolve("agent.p12.pass")
    val _        = Files.writeString(password, s"${StackFiles.IdentityPassword.reveal}\n")
    ownerOnly(path = password)
    val file     = Files.writeString(
      directory.resolve("config.yml"),
      agentYaml(material = material, gatewayHost = gatewayHost, gatewayPort = gatewayPort, pin = pin, obsUrl = obsUrl),
    )
    AgentConfigReader(environment = Map(LocalStack.ObsPasswordVariable -> StackFiles.ObsPassword))
      .read(file = file)
      .left
      .map(error => s"agent configuration: ${error.message}")

  private def agentYaml(
    material:    StackFiles.Material,
    gatewayHost: String,
    gatewayPort: Int,
    pin:         CertificateFingerprint,
    obsUrl:      String,
  ): String =
    val identity = material.agentIdentity.toAbsolutePath.normalize
    s"""gateway:
       |  host: "$gatewayHost"
       |  port: $gatewayPort
       |  certificates: [ "${pin.canonical}" ]
       |identity:
       |  file: "$identity"
       |  password_file: agent.p12.pass
       |obs:
       |  url: "$obsUrl"
       |  password_env: ${LocalStack.ObsPasswordVariable}
       |""".stripMargin

  /** Uni keeps the `SSLContext` from the first WebSocket in this JVM. Drop it so this agent installs its own. */
  private def openAgent(config: AgentConfig): Either[String, Design] =
    forgetSharedClient()
    TlsGatewayDialer.open(config = config).left.map(error => s"agent identity: ${error.message}").flatMap { dialer =>
      try Right(AgentDesign.of(config = config, gateway = dialer))
      catch case error: IllegalStateException => Left(agentDesignFailed(error))
    }

  private def agentDesignFailed(error: IllegalStateException): String =
    Option(error.getMessage).filterNot(_.isBlank).getOrElse("the agent design failed")

  private def welcomed(control: RelayControl): Either[String, Unit] =
    control
      .connect()
      .left
      .map(unreachable => s"the agent cannot reach the relay: ${unreachable.detail}")
      .flatMap(_ => awaitWelcome(control = control, deadline = System.currentTimeMillis() + WelcomeTimeoutMillis))

  private def refusalOf(control: RelayControl): Option[String] =
    control.connect() match
      case Left(unreachable) => Some(unreachable.detail)
      case Right(_)          => None

  @tailrec
  private def awaitWelcome(control: RelayControl, deadline: Long): Either[String, Unit] =
    if control.limits.isDefined then Right(())
    else if System.currentTimeMillis() > deadline then Left("the relay did not welcome the agent")
    else
      Thread.sleep(PollMillis)
      awaitWelcome(control = control, deadline = deadline)

  private def reservedPort(): Int =
    val socket = new ServerSocket(0, 1, InetAddress.getByName(ListenHost))
    try socket.getLocalPort
    finally socket.close()

  private def forgetSharedClient(): Unit =
    val holder = Class.forName("wvlet.uni.http.JavaWebSocketClient$")
    val module = holder.getField("MODULE$").get(null)
    val field  = holder.getDeclaredField("sharedHttpClient$lzy1")
    field.setAccessible(true)
    field.set(module, null)

  private def ownerOnly(path: Path): Unit =
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------")): Unit
