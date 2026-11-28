package com.worxbend.obsctl.e2e

import com.worxbend.obsctl.agent.AgentDesign
import com.worxbend.obsctl.agent.adapter.AgentConfigReader
import com.worxbend.obsctl.agent.application.RelayControl
import com.worxbend.obsctl.agent.domain.AgentConfig
import com.worxbend.obsctl.kernel.{CertificateFingerprint, Sensitive}
import com.worxbend.obsctl.protocol.tunnel.ObsStatus
import com.worxbend.obsctl.relay.RelayDesign
import com.worxbend.obsctl.relay.adapter.{ListenerFailed, RelayConfigReader, RelayListeners, StopSignal}
import com.worxbend.obsctl.relay.domain.RelayConfig
import com.worxbend.obsctl.testkit.{FakeObsServer, FakeObsSettings}
import java.io.PrintStream
import java.nio.file.{Files, Path}
import java.security.SecureRandom
import java.util.{Base64, Comparator}
import scala.annotation.tailrec
import scala.util.Using

/** Where the stack finds OBS: a `FakeObsServer` it starts itself, or an OBS already running at `url`. */
enum ObsTarget:
  case Fake
  case At(url: String)

/** `plainPort` 0 lets the system choose. */
final case class StackOptions(obs: ObsTarget, plainPort: Int)

/** What a running stack offers: the address a client dials, and the fake OBS when the stack started one. */
final case class RunningStack(clientUrl: String, obsUrl: String, obs: ObsStatus, fakeObs: Option[FakeObsServer])

/** Relay, agent and, unless an OBS URL is given, a `FakeObsServer`, in one JVM (SPEC 10, End-to-end). The agent
  * reaches the relay through `DirectGatewayDialer`, so nothing here uses TLS; the certificate fingerprints are
  * stand-ins that only the headers carry.
  *
  * `./mill e2e.test.runMain com.worxbend.obsctl.e2e.LocalStack [--obs-url ws://host:port] [--port N]` serves until
  * Ctrl-C. The OBS password comes from `OBS_WEBSOCKET_PASSWORD`, as in the agent's configuration; the gateway password
  * from `OBSCTL_GATEWAY_PASSWORD`, or one is generated for the run and printed.
  */
object LocalStack:
  val GatewayPasswordVariable: String = "OBSCTL_GATEWAY_PASSWORD"
  val ObsPasswordVariable: String     = "OBS_WEBSOCKET_PASSWORD"

  private val Succeeded  = 0
  private val Failed     = 1
  private val UsageError = 2

  /** The relay's internal plain port (SPEC 4.4); obs-websocket itself usually holds 4455 on the same machine. */
  private val DefaultPlainPort = 8455
  private val MaxPort          = 65535

  private val GeneratedPasswordBytes = 18
  private val WelcomeTimeoutMillis   = 5000L
  private val PollMillis             = 10L

  private val GatewayStandIn: CertificateFingerprint = standIn(digit = '1')
  private val AgentStandIn: CertificateFingerprint   = standIn(digit = '2')

  private val Usage =
    s"usage: LocalStack [--obs-url ws://host:port] [--port N]   (default: a fake OBS, port $DefaultPlainPort)"

  def main(args: Array[String]): Unit =
    val stop = StopSignal.onTermination()
    sys.exit(serve(args = args.toSeq, environment = sys.env, out = System.out, err = System.err, stop = stop))

  /** Returns the exit code; serves until `stop` is requested, then marks `stop` finished. */
  def serve(args: Seq[String], environment: Map[String, String], out: PrintStream, err: PrintStream, stop: StopSignal)
    : Int =
    try
      parse(args = args, options = StackOptions(obs = ObsTarget.Fake, plainPort = DefaultPlainPort)) match
        case Left(problem) =>
          err.println(problem)
          err.println(Usage)
          UsageError
        case Right(options) =>
          val (password, origin) = environment.get(GatewayPasswordVariable) match
            case Some(chosen) => (chosen, s"from $GatewayPasswordVariable")
            case None => (generatedPassword(), s"generated for this run; set $GatewayPasswordVariable to choose one")
          run(options = options, gatewayPassword = Sensitive(password), environment = environment) { stack =>
            describe(stack = stack, password = password, origin = origin, out = out)
            stop.awaitRequest()
          } match
            case Left(problem) =>
              err.println(s"LocalStack cannot start: $problem")
              Failed
            case Right(()) =>
              out.println("LocalStack stopped")
              Succeeded
    finally stop.markFinished()

  /** Starts the stack, runs `body` against it and stops it again; `Left` says why it could not start. */
  def run[A](options: StackOptions, gatewayPassword: Sensitive[String], environment: Map[String, String])(
    body: RunningStack => A
  ): Either[String, A] =
    options.obs match
      case ObsTarget.At(url) =>
        withRelayAndAgent(
          plainPort       = options.plainPort,
          obsUrl          = url,
          gatewayPassword = gatewayPassword,
          environment     = environment,
          fakeObs         = None,
        )(body)
      case ObsTarget.Fake =>
        val obsPassword = environment.getOrElse(ObsPasswordVariable, generatedPassword())
        val settings    = FakeObsSettings.withPassword(password = Sensitive(obsPassword))
        Using.resource(FakeObsServer.start(settings = settings)) { fake =>
          withRelayAndAgent(
            plainPort       = options.plainPort,
            obsUrl          = fake.url,
            gatewayPassword = gatewayPassword,
            environment     = environment.updated(ObsPasswordVariable, obsPassword),
            fakeObs         = Some(fake),
          )(body)
        }

  private def withRelayAndAgent[A](
    plainPort:       Int,
    obsUrl:          String,
    gatewayPassword: Sensitive[String],
    environment:     Map[String, String],
    fakeObs:         Option[FakeObsServer],
  )(body: RunningStack => A): Either[String, A] =
    loadConfigs(plainPort = plainPort, obsUrl = obsUrl, gatewayPassword = gatewayPassword, environment = environment)
      .flatMap: (relayConfig, agentConfig) =>
        try
          RelayDesign.of(config = relayConfig).withSession { relaySession =>
            val ports  = relaySession.build[RelayListeners].ports
            val plain  = ports.flatMap(_.plain).getOrElse(throw IllegalStateException("the plain listener is off"))
            val dialer = DirectGatewayDialer(
              tlsSidePort      = ports.fold(0)(_.tls),
              agentCertificate = relayConfig.trust.agentCertificates.head,
            )
            AgentDesign.of(config = agentConfig, gateway = dialer).withSession { agentSession =>
              val control = agentSession.build[RelayControl]
              for
                obs <-
                  control.connect().left.map(unreachable => s"the agent cannot reach the relay: ${unreachable.detail}")
                _ <- awaitWelcome(control = control, deadline = System.currentTimeMillis() + WelcomeTimeoutMillis)
              yield body(RunningStack(
                clientUrl = s"ws://127.0.0.1:$plain",
                obsUrl    = obsUrl,
                obs       = obs,
                fakeObs   = fakeObs,
              ))
            }
          }
        catch case failed: ListenerFailed => Left(failed.getMessage)

  /** Writes both configuration files and reads them with the readers the binaries use; the files are gone after. */
  private def loadConfigs(
    plainPort:       Int,
    obsUrl:          String,
    gatewayPassword: Sensitive[String],
    environment:     Map[String, String],
  ): Either[String, (RelayConfig, AgentConfig)] =
    val directory = Files.createTempDirectory("obsctl-local-stack")
    try
      val _         = Files.writeString(directory.resolve("gateway_password"), gatewayPassword.reveal)
      val _         = Files.writeString(directory.resolve("agent.p12.pass"), "unused: no TLS in one JVM")
      val relayFile = Files.writeString(directory.resolve("relay.yml"), relayYaml(plainPort = plainPort))
      val agentFile = Files.writeString(directory.resolve("config.yml"), agentYaml(obsUrl = obsUrl))
      for
        relay <- RelayConfigReader(environment = environment, random = SecureRandom())
                   .read(file = relayFile)
                   .left
                   .map(error => s"relay configuration: ${error.message}")
        agent <- AgentConfigReader(environment = environment)
                   .read(file = agentFile)
                   .left
                   .map(error => s"agent configuration: ${error.message}")
      yield (relay, agent)
    finally deleteTree(directory = directory)

  private def relayYaml(plainPort: Int): String =
    s"""listen:
       |  host: 127.0.0.1
       |  plain: { port: $plainPort, enabled: true }
       |  tls:   { port: 0 }
       |password_file: gateway_password
       |gateway_certificates: [ "${GatewayStandIn.canonical}" ]
       |agent:
       |  certificates: [ "${AgentStandIn.canonical}" ]
       |clients: []
       |""".stripMargin

  private def agentYaml(obsUrl: String): String =
    s"""gateway:
       |  host: 127.0.0.1
       |  certificates: [ "${GatewayStandIn.canonical}" ]
       |identity:
       |  file: agent.p12
       |  password_file: agent.p12.pass
       |obs:
       |  url: "$obsUrl"
       |  password_env: $ObsPasswordVariable
       |""".stripMargin

  /** A client is refused with 503 until the relay has welcomed the agent. */
  @tailrec
  private def awaitWelcome(control: RelayControl, deadline: Long): Either[String, Unit] =
    if control.limits.isDefined then Right(())
    else if System.currentTimeMillis() > deadline then Left("the relay did not welcome the agent")
    else
      Thread.sleep(PollMillis)
      awaitWelcome(control = control, deadline = deadline)

  @tailrec
  private def parse(args: Seq[String], options: StackOptions): Either[String, StackOptions] = args match
    case Seq()                      => Right(options)
    case "--obs-url" +: url +: rest => parse(args = rest, options = options.copy(obs = ObsTarget.At(url = url)))
    case "--port" +: number +: rest =>
      number.toIntOption.filter(port => port >= 0 && port <= MaxPort) match
        case Some(port) => parse(args = rest, options = options.copy(plainPort = port))
        case None       => Left(s"--port takes a number between 0 and $MaxPort, not '$number'")
    case other +: _ => Left(s"unknown or incomplete argument '$other'")

  private def describe(stack: RunningStack, password: String, origin: String, out: PrintStream): Unit =
    val obsLine = stack.fakeObs.fold(s"using the OBS at ${stack.obsUrl}")(fake =>
      s"started a fake OBS at ${fake.url} (no OBS URL given)"
    )
    val versions =
      Seq(stack.obs.obsStudioVersion.map(v => s"OBS $v"), stack.obs.obsWebSocketVersion.map(v => s"obs-websocket $v"))
        .flatten
        .mkString(", ")
    out.println(s"LocalStack: $obsLine")
    out.println(s"LocalStack: relay and agent are running in this JVM; OBS reachable: ${stack.obs.reachable} $versions")
    out.println(s"Connect a client to: ${stack.clientUrl}")
    out.println(s"Gateway password:    $password ($origin)")
    out.println("Stop with Ctrl-C.")

  private def generatedPassword(): String =
    val bytes = new Array[Byte](GeneratedPasswordBytes)
    SecureRandom().nextBytes(bytes)
    Base64.getUrlEncoder.withoutPadding().encodeToString(bytes)

  private def standIn(digit: Char): CertificateFingerprint =
    CertificateFingerprint
      .parse(text = s"sha256:${digit.toString * 64}")
      .fold(error => throw IllegalStateException(error.message), identity)

  private def deleteTree(directory: Path): Unit =
    Files.walk(directory).sorted(Comparator.reverseOrder()).forEach(path => Files.delete(path))
