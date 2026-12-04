package com.worxbend.obsctl.relay

import com.worxbend.obsctl.kernel.{PemCertificate, StopSignal}
import com.worxbend.obsctl.relay.adapter.{
  CertificateEditError,
  ListenerFailed,
  RelayCertificates,
  RelayCli,
  RelayCommand,
  RelayConfigReader,
  RelayListeners,
}
import com.worxbend.obsctl.relay.application.DescribeConfiguration
import com.worxbend.obsctl.relay.domain.RelayConfig
import java.io.PrintStream
import java.nio.file.Path
import java.security.SecureRandom

/** `obsctl-relay`: command line, then configuration, then the `Design`, then the command. */
object Main:
  private val Succeeded            = 0
  private val InvalidConfiguration = 1
  private val UsageError           = 2
  private val CannotListen         = 3

  def main(args: Array[String]): Unit =
    val stop = StopSignal.onTermination()
    sys.exit(run(args = args.toSeq, environment = sys.env, out = System.out, err = System.err, stop = stop))

  /** Returns the process exit code. `run` serves until `stop` is requested; every command marks `stop` finished. */
  def run(
    args:        Seq[String],
    environment: Map[String, String],
    out:         PrintStream,
    err:         PrintStream,
    stop:        StopSignal,
  ): Int =
    try
      RelayCli.parse(args = args) match
        case Left(problem) =>
          err.println(problem)
          UsageError
        case Right(None)                          => Succeeded
        case Right(Some(RelayCommand.Help(text))) =>
          out.println(text)
          Succeeded
        case Right(Some(RelayCommand.Check(file))) =>
          withConfig(configFile = file, environment = environment, err = err)(config =>
            check(config = config, configFile = file, out = out)
          )
        case Right(Some(RelayCommand.Fingerprint(certificate))) =>
          printFingerprint(certificate = certificate, out = out, err = err)
        case Right(Some(RelayCommand.CertList(configFile))) =>
          listCertificates(file = configFile, environment = environment, out = out, err = err)
        case Right(Some(RelayCommand.CertAdd(configFile, holder, certificate))) =>
          report(
            attempt = RelayCertificates.add(
              file        = configFile,
              environment = environment,
              holder      = holder,
              certificate = certificate,
            ),
            err = err,
          )
        case Right(Some(RelayCommand.CertRemove(configFile, fingerprint))) =>
          report(
            attempt = RelayCertificates.remove(
              file        = configFile,
              environment = environment,
              fingerprint = fingerprint,
            ),
            err = err,
          )
        case Right(Some(RelayCommand.Run(configFile))) =>
          withConfig(configFile = configFile, environment = environment, err = err)(config =>
            serve(
              config      = config,
              configFile  = configFile,
              environment = environment,
              out         = out,
              err         = err,
              stop        = stop,
            )
          )
    finally stop.markFinished()

  private def withConfig(configFile: Path, environment: Map[String, String], err: PrintStream)(
    command: RelayConfig => Int
  ): Int =
    RelayConfigReader(environment = environment, random = SecureRandom()).read(file = configFile) match
      case Left(error) =>
        err.println(s"$configFile: ${error.message}")
        InvalidConfiguration
      case Right(config) => command(config)

  private def printFingerprint(certificate: Path, out: PrintStream, err: PrintStream): Int =
    PemCertificate.read(file = certificate) match
      case Left(error) =>
        err.println(error.message)
        InvalidConfiguration
      case Right(read) =>
        out.println(read.fingerprint.canonical)
        out.println(s"expires ${read.expiresAt}")
        Succeeded

  private def listCertificates(file: Path, environment: Map[String, String], out: PrintStream, err: PrintStream): Int =
    RelayCertificates.list(file = file, environment = environment) match
      case Left(error) =>
        err.println(error.message)
        InvalidConfiguration
      case Right(lines) =>
        lines.foreach(line => out.println(line))
        Succeeded

  private def report(attempt: Either[CertificateEditError, Unit], err: PrintStream): Int = attempt match
    case Left(error) =>
      err.println(error.message)
      InvalidConfiguration
    case Right(_) => Succeeded

  private def check(config: RelayConfig, configFile: Path, out: PrintStream): Int =
    val summary = RelayDesign.of(config = config).run((describe: DescribeConfiguration) => describe.summary)
    out.println(s"$configFile is valid; it applies:")
    summary.foreach(line => out.println(line))
    Succeeded

  // Leaving `run` shuts the design down, which stops the watcher and both listeners.
  private def serve(
    config:      RelayConfig,
    configFile:  Path,
    environment: Map[String, String],
    out:         PrintStream,
    err:         PrintStream,
    stop:        StopSignal,
  ): Int =
    try
      RelayDesign
        .watching(config = config, file = configFile, environment = environment, random = SecureRandom())
        .run { (listeners: RelayListeners) =>
          listeners.ports.foreach(ports =>
            out.println(s"obsctl-relay is running on ${config.listen.host}: ${ports.description}")
          )
          stop.awaitRequest()
        }
      out.println("obsctl-relay stopped")
      Succeeded
    catch
      case failed: ListenerFailed =>
        err.println(failed.getMessage)
        CannotListen
