package com.worxbend.obsctl.agent

import com.worxbend.obsctl.agent.adapter.{
  AgentCli,
  AgentCommand,
  AgentConfigReader,
  FileRelayPins,
  TlsGatewayDialer,
  TrustError,
  TrustFile,
}
import com.worxbend.obsctl.agent.application.RelayControl
import com.worxbend.obsctl.agent.domain.{AgentConfig, GatewayDialer}
import com.worxbend.obsctl.kernel.{CertificateFingerprint, StopSignal}
import java.io.PrintStream
import java.nio.file.Path

/** `obsctl-agent`: command line, then configuration, then the `Design`, then the command. */
object Main:
  private val Succeeded  = 0
  private val Failed     = 1
  private val UsageError = 2

  def main(args: Array[String]): Unit =
    val stop = StopSignal.onTermination()
    sys.exit(run(args = args.toSeq, environment = sys.env, out = System.out, err = System.err, stop = stop))

  /** The binary path: load the identity and dial the relay's TLS door. */
  def run(
    args:        Seq[String],
    environment: Map[String, String],
    out:         PrintStream,
    err:         PrintStream,
    stop:        StopSignal,
  ): Int =
    dispatch(args = args, environment = environment, injected = None, out = out, err = err, stop = stop)

  /** Returns the process exit code: 1 when the configuration is invalid or the relay cannot be reached. `run` serves
    * until `stop` is requested; every command marks `stop` finished. Tests pass `gateway` so they do not load a PKCS#12
    * identity.
    */
  def run(
    args:        Seq[String],
    environment: Map[String, String],
    gateway:     GatewayDialer,
    out:         PrintStream,
    err:         PrintStream,
    stop:        StopSignal,
  ): Int =
    dispatch(args = args, environment = environment, injected = Some(gateway), out = out, err = err, stop = stop)

  private def dispatch(
    args:        Seq[String],
    environment: Map[String, String],
    injected:    Option[GatewayDialer],
    out:         PrintStream,
    err:         PrintStream,
    stop:        StopSignal,
  ): Int =
    try
      AgentCli.parse(args = args) match
        case Left(problem) =>
          err.println(problem)
          UsageError
        case Right(None)                               => Succeeded
        case Right(Some(AgentCommand.Run(configFile))) =>
          runAgent(
            configFile  = configFile,
            environment = environment,
            injected    = injected,
            out         = out,
            err         = err,
            stop        = stop,
          )
        case Right(Some(AgentCommand.TrustAdd(configFile, fingerprint))) =>
          changeTrust(configFile = configFile, environment = environment, out = out, err = err)(config =>
            TrustFile.add(directory = config.directory, seed = config.gateway.certificates, fingerprint = fingerprint)
          )
        case Right(Some(AgentCommand.TrustReplace(configFile, fingerprint))) =>
          changeTrust(configFile = configFile, environment = environment, out = out, err = err)(config =>
            TrustFile.replace(directory = config.directory, fingerprint = fingerprint)
          )
    finally stop.markFinished()

  private def runAgent(
    configFile:  Path,
    environment: Map[String, String],
    injected:    Option[GatewayDialer],
    out:         PrintStream,
    err:         PrintStream,
    stop:        StopSignal,
  ): Int =
    withConfig(configFile = configFile, environment = environment, err = err) { config =>
      requireTrust(config = config, err = err) match
        case Some(code) => code
        case None       => serveReady(config = config, injected = injected, out = out, err = err, stop = stop)
    }

  private def requireTrust(config: AgentConfig, err: PrintStream): Option[Int] =
    FileRelayPins.open(directory = config.directory, seed = config.gateway.certificates) match
      case Left(error) =>
        err.println(error.message)
        Some(Failed)
      case Right(_) => None

  private def serveReady(
    config:   AgentConfig,
    injected: Option[GatewayDialer],
    out:      PrintStream,
    err:      PrintStream,
    stop:     StopSignal,
  ): Int =
    injected match
      case Some(dialer) => serve(config = config, gateway = dialer, out = out, err = err, stop = stop)
      case None         => serveIdentity(config = config, out = out, err = err, stop = stop)

  private def serveIdentity(config: AgentConfig, out: PrintStream, err: PrintStream, stop: StopSignal): Int =
    TlsGatewayDialer.open(config = config) match
      case Left(error) =>
        err.println(error.message)
        Failed
      case Right(dialer) => serve(config = config, gateway = dialer, out = out, err = err, stop = stop)

  private def changeTrust(
    configFile:  Path,
    environment: Map[String, String],
    out:         PrintStream,
    err:         PrintStream,
  )(change: AgentConfig => Either[TrustError, Set[CertificateFingerprint]]): Int =
    withConfig(configFile = configFile, environment = environment, err = err) { config =>
      change(config) match
        case Left(error) =>
          err.println(error.message)
          Failed
        case Right(pins) =>
          out.println(TrustFile.listed(pins))
          Succeeded
    }

  private def withConfig(configFile: Path, environment: Map[String, String], err: PrintStream)(
    command: AgentConfig => Int
  ): Int =
    AgentConfigReader(environment = environment).read(file = configFile) match
      case Left(error) =>
        err.println(s"$configFile: ${error.message}")
        Failed
      case Right(config) => command(config)

  // Leaving `run` shuts the design down, which closes the control channel.
  private def serve(config: AgentConfig, gateway: GatewayDialer, out: PrintStream, err: PrintStream, stop: StopSignal)
    : Int =
    val exitCode = AgentDesign.of(config = config, gateway = gateway).run { (control: RelayControl) =>
      control.connect() match
        case Left(unreachable) =>
          err.println(s"cannot reach the relay: ${unreachable.detail}")
          Failed
        case Right(obs) =>
          out.println(s"obsctl-agent is running; OBS reachable: ${obs.reachable}")
          stop.awaitRequest()
          Succeeded
    }
    if exitCode == Succeeded then out.println("obsctl-agent stopped")
    exitCode
