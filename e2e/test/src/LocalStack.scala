package com.worxbend.obsctl.e2e

import com.worxbend.obsctl.agent.AgentDesign
import com.worxbend.obsctl.agent.adapter.AgentConfigReader
import com.worxbend.obsctl.agent.application.{ReconnectSchedule, RelayControl}
import com.worxbend.obsctl.agent.domain.{AgentConfig, GatewayDialer}
import com.worxbend.obsctl.kernel.{CertificateFingerprint, Sensitive, StopSignal}
import com.worxbend.obsctl.protocol.tunnel.ObsStatus
import com.worxbend.obsctl.relay.RelayDesign
import com.worxbend.obsctl.relay.adapter.{ListenerFailed, RelayConfigReader, RelayListeners}
import com.worxbend.obsctl.relay.domain.RelayConfig
import com.worxbend.obsctl.testkit.{FakeObsServer, FakeObsSettings}
import java.io.PrintStream
import java.net.{DatagramSocket, InetAddress}
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.security.SecureRandom
import java.util.{Base64, Comparator}
import scala.annotation.tailrec
import scala.util.{Try, Using}
import wvlet.uni.design.{Design, Session}

/** Where the stack finds OBS: a `FakeObsServer` it starts itself, or an OBS already running at `url`. */
enum ObsTarget:
  case Fake
  case At(url: String)

/** `host` is what the relay's listeners bind (`listen.host`); `plainPort` 0 lets the system choose. */
final case class StackOptions(obs: ObsTarget, host: String, plainPort: Int)

/** A relay and fake OBS, with a way to start and stop the agent against them. */
final case class RelayDoor(clientUrl: String, fake: FakeObsServer, connectAgent: () => Either[String, AgentLease])

/** One running agent. `close` stops it and leaves the relay up. */
final class AgentLease(session: Session) extends AutoCloseable:
  def close(): Unit = session.close()

/** What a running stack offers: the address a client dials, with a note when that is not simply the bound host, and
  * the fake OBS when the stack started one.
  */
final case class RunningStack(
  clientUrl:  String,
  clientNote: Option[String],
  obsUrl:     String,
  obs:        ObsStatus,
  fakeObs:    Option[FakeObsServer],
)

/** Relay, agent and, unless an OBS URL is given, a `FakeObsServer`, in one JVM (SPEC 10, End-to-end). The agent
  * reaches the relay through `DirectGatewayDialer`, so nothing here uses TLS; the certificate fingerprints are
  * stand-ins that only the headers carry.
  *
  * `./mill e2e.test.runMain com.worxbend.obsctl.e2e.LocalStack [--obs-url ws://host:port] [--host ADDRESS] [--port N]`
  * serves until Ctrl-C. The OBS password comes from `OBS_WEBSOCKET_PASSWORD`, as in the agent's configuration; the
  * gateway password from `OBSCTL_GATEWAY_PASSWORD`, or one is generated for the run and printed.
  *
  * `--host` lets a phone or another machine on the network reach the stack. Both relay listeners bind it, and with no
  * edge in front the TLS-side one trusts whatever certificate header a caller sends (R9): use it on a trusted network.
  */
object LocalStack:
  val GatewayPasswordVariable: String = "OBSCTL_GATEWAY_PASSWORD"
  val ObsPasswordVariable: String     = "OBS_WEBSOCKET_PASSWORD"
  val DefaultHost: String             = "127.0.0.1"

  private val Succeeded  = 0
  private val Failed     = 1
  private val UsageError = 2

  /** The relay's internal plain port (SPEC 4.4); obs-websocket itself usually holds 4455 on the same machine. */
  private val DefaultPlainPort = 8455
  private val MaxPort          = 65535

  private val GeneratedPasswordBytes = 18
  private val WelcomeTimeoutMillis   = 5000L
  private val PollMillis             = 10L

  // TEST-NET-1 (RFC 5737): connecting a UDP socket towards it picks this machine's default route and sends nothing.
  private val RouteProbeAddress = "192.0.2.1"
  private val RouteProbePort    = 9

  private val GatewayStandIn: CertificateFingerprint = standIn(digit = '1')
  private val AgentStandIn: CertificateFingerprint   = standIn(digit = '2')

  private val Usage =
    "usage: LocalStack [--obs-url ws://host:port] [--host ADDRESS] [--port N]" +
      s"   (default: a fake OBS, $DefaultHost, port $DefaultPlainPort)"

  def main(args: Array[String]): Unit =
    val stop = StopSignal.onTermination()
    sys.exit(serve(args = args.toSeq, environment = sys.env, out = System.out, err = System.err, stop = stop))

  /** Returns the exit code; serves until `stop` is requested, then marks `stop` finished. */
  def serve(args: Seq[String], environment: Map[String, String], out: PrintStream, err: PrintStream, stop: StopSignal)
    : Int =
    try
      parse(
        args    = args,
        options = StackOptions(obs = ObsTarget.Fake, host = DefaultHost, plainPort = DefaultPlainPort),
      ) match
        case Left(problem) =>
          err.println(problem)
          err.println(Usage)
          UsageError
        case Right(options) =>
          // A password the owner chose is never printed; a generated one must be, or no client could use the stack.
          val (password, passwordLine) = environment.get(GatewayPasswordVariable) match
            case Some(chosen) => (chosen, s"from $GatewayPasswordVariable")
            case None         =>
              val generated = generatedPassword()
              (generated, s"$generated (generated for this run; set $GatewayPasswordVariable to choose one)")
          run(options = options, gatewayPassword = Sensitive(password), environment = environment) { stack =>
            describe(stack = stack, host = options.host, passwordLine = passwordLine, out = out)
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
          host            = options.host,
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
            host            = options.host,
            plainPort       = options.plainPort,
            obsUrl          = fake.url,
            gatewayPassword = gatewayPassword,
            environment     = environment.updated(ObsPasswordVariable, obsPassword),
            fakeObs         = Some(fake),
          )(body)
        }

  private def withRelayAndAgent[A](
    host:            String,
    plainPort:       Int,
    obsUrl:          String,
    gatewayPassword: Sensitive[String],
    environment:     Map[String, String],
    fakeObs:         Option[FakeObsServer],
  )(body: RunningStack => A): Either[String, A] =
    loadConfigs(
      host            = host,
      plainPort       = plainPort,
      obsUrl          = obsUrl,
      gatewayPassword = gatewayPassword,
      environment     = environment,
    ).flatMap: (relayConfig, agentConfig) =>
      try
        RelayDesign.of(config = relayConfig).withSession { relaySession =>
          val ports = relaySession.build[RelayListeners].ports
          val plain = ports.flatMap(_.plain).getOrElse(throw IllegalStateException("the plain listener is off"))
          val (dialHost, dialNote) = reachableHost(listenHost = host, port = plain)
          val dialer               = DirectGatewayDialer(
            host             = dialHost,
            tlsSidePort      = ports.fold(0)(_.tls),
            agentCertificate = relayConfig.trust.agentCertificates.head,
          )
          agentDesign(config = agentConfig, gateway = dialer).withSession { agentSession =>
            val control = agentSession.build[RelayControl]
            for
              obs <-
                control.connect().left.map(unreachable => s"the agent cannot reach the relay: ${unreachable.detail}")
              _ <- awaitWelcome(control = control, deadline = System.currentTimeMillis() + WelcomeTimeoutMillis)
            yield body(RunningStack(
              clientUrl  = s"ws://$dialHost:$plain",
              clientNote = dialNote,
              obsUrl     = obsUrl,
              obs        = obs,
              fakeObs    = fakeObs,
            ))
          }
        }
      catch case failed: ListenerFailed => Left(failed.getMessage)

  /** Relay and fake OBS only. `connectAgent` starts an agent against that relay; closing the lease stops it. */
  def withDoor[A](gatewayPassword: Sensitive[String], environment: Map[String, String])(body: RelayDoor => A)
    : Either[String, A] =
    val obsPassword = environment.getOrElse(ObsPasswordVariable, generatedPassword())
    val settings    = FakeObsSettings.withPassword(password = Sensitive(obsPassword))
    Using.resource(FakeObsServer.start(settings = settings)) { fake =>
      loadConfigs(
        host            = DefaultHost,
        plainPort       = 0,
        obsUrl          = fake.url,
        gatewayPassword = gatewayPassword,
        environment     = environment.updated(ObsPasswordVariable, obsPassword),
      ).flatMap { (relayConfig, agentConfig) =>
        val relaySession = RelayDesign.of(config = relayConfig).newSession
        // Nullary on purpose: `start()` is the by-name overload, which shuts the session down after the body.
        relaySession.start
        try
          val ports         = relaySession.build[RelayListeners].ports
          val plain         = ports.flatMap(_.plain).getOrElse(throw IllegalStateException("the plain listener is off"))
          val (dialHost, _) = reachableHost(listenHost = DefaultHost, port = plain)
          val dialer        = DirectGatewayDialer(
            host             = dialHost,
            tlsSidePort      = ports.fold(0)(_.tls),
            agentCertificate = relayConfig.trust.agentCertificates.head,
          )
          Right(body(RelayDoor(
            clientUrl    = s"ws://$dialHost:$plain",
            fake         = fake,
            connectAgent = () => openAgent(config = agentConfig, gateway = dialer),
          )))
        catch case failed: ListenerFailed => Left(failed.getMessage)
        finally relaySession.close()
      }
    }

  private def agentDesign(config: AgentConfig, gateway: GatewayDialer): Design =
    AgentDesign.of(config = config, gateway = gateway) +
      Design.newDesign.bindInstance[ReconnectSchedule](ReconnectSchedule.Prompt)

  private def openAgent(config: AgentConfig, gateway: GatewayDialer)
    : Either[String, AgentLease] =
    val session = agentDesign(config = config, gateway = gateway).newSession
    // Nullary on purpose: `start()` is the by-name overload, which shuts the session down after the body.
    session.start
    val control = session.build[RelayControl]
    val started =
      for
        _ <- control.connect().left.map(unreachable => s"the agent cannot reach the relay: ${unreachable.detail}")
        _ <- awaitWelcome(control = control, deadline = System.currentTimeMillis() + WelcomeTimeoutMillis)
      yield AgentLease(session = session)
    started.left.foreach(_ => session.close())
    started

  /** Writes both configuration files and reads them with the readers the binaries use; the files are gone after. */
  private def loadConfigs(
    host:            String,
    plainPort:       Int,
    obsUrl:          String,
    gatewayPassword: Sensitive[String],
    environment:     Map[String, String],
  ): Either[String, (RelayConfig, AgentConfig)] =
    val directory = Files.createTempDirectory("obsctl-local-stack")
    try
      val gatewayFile  = directory.resolve("gateway_password")
      val identityFile = directory.resolve("agent.p12.pass")
      val _            = Files.writeString(gatewayFile, gatewayPassword.reveal)
      val _            = Files.writeString(identityFile, "unused: no TLS in one JVM")
      ownerOnly(path = gatewayFile)
      ownerOnly(path = identityFile)
      val relayFile = Files.writeString(directory.resolve("relay.yml"), relayYaml(host = host, plainPort = plainPort))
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

  private def relayYaml(host: String, plainPort: Int): String =
    s"""listen:
       |  host: "$host"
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

  /** The host, in URL form, that a client and the agent dial for a relay bound to `listenHost`, and a note for the
    * owner when that is not simply the bound host. A wildcard is no address to dial, so the address of the default
    * route stands in: the one a phone on the same network reaches.
    */
  private def reachableHost(listenHost: String, port: Int): (String, Option[String]) =
    val isWildcard = Try(InetAddress.ofLiteral(listenHost)).toOption.exists(_.isAnyLocalAddress)
    if !isWildcard then (urlHost(host = listenHost), None)
    else
      defaultRouteAddress() match
        case Some(address) => (address, Some("listening on every address of this machine"))
        case None          =>
          val note = "listening on every address of this machine, but it has no network route; from another machine " +
            s"dial this machine's address on port $port"
          (DefaultHost, Some(note))

  private def urlHost(host: String): String = if host.contains(':') then s"[$host]" else host

  /** None when this machine has no route beyond loopback. */
  private def defaultRouteAddress(): Option[String] =
    Try(Using.resource(DatagramSocket()) { socket =>
      socket.connect(InetAddress.ofLiteral(RouteProbeAddress), RouteProbePort)
      socket.getLocalAddress
    }).toOption.filterNot(address => address.isAnyLocalAddress || address.isLoopbackAddress).map(_.getHostAddress)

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
    case "--host" +: host +: rest   => parse(args = rest, options = options.copy(host = host))
    case "--port" +: number +: rest =>
      number.toIntOption.filter(port => port >= 0 && port <= MaxPort) match
        case Some(port) => parse(args = rest, options = options.copy(plainPort = port))
        case None       => Left(s"--port takes a number between 0 and $MaxPort, not '$number'")
    case other +: _ => Left(s"unknown or incomplete argument '$other'")

  private def describe(stack: RunningStack, host: String, passwordLine: String, out: PrintStream): Unit =
    val obsLine = stack.fakeObs.fold(s"using the OBS at ${stack.obsUrl}")(fake =>
      s"started a fake OBS at ${fake.url} (no OBS URL given)"
    )
    val versions =
      Seq(stack.obs.obsStudioVersion.map(v => s"OBS $v"), stack.obs.obsWebSocketVersion.map(v => s"obs-websocket $v"))
        .flatten
        .mkString(", ")
    out.println(s"LocalStack: $obsLine")
    out.println(s"LocalStack: relay and agent are running in this JVM; OBS reachable: ${stack.obs.reachable} $versions")
    out.println(s"Connect a client to: ${stack.clientUrl}${stack.clientNote.fold("")(note => s" ($note)")}")
    out.println(s"Gateway password:    $passwordLine")
    if !isLoopback(host = host) then
      out.println(s"Warning: the agent route is open to this network on $host (R9); use only on a trusted network.")
    out.println("Stop with Ctrl-C.")

  private def isLoopback(host: String): Boolean = Try(InetAddress.getByName(host)).toOption.exists(_.isLoopbackAddress)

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

  private def ownerOnly(path: Path): Unit =
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------")): Unit
