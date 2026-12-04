package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.{CertificateFingerprint, CommandArguments}
import com.worxbend.obsctl.relay.domain.CertificateHolder
import java.nio.file.Path
import wvlet.uni.cli.launcher.{argument, command, option, Launcher}

/** A command line, parsed. */
enum RelayCommand:
  case Check(configFile: Path)
  case Run(configFile: Path)
  case Help(text: String)
  case Fingerprint(certificate: Path)
  case CertList(configFile: Path)
  case CertAdd(configFile: Path, holder: CertificateHolder, certificate: Path)
  case CertRemove(configFile: Path, fingerprint: CertificateFingerprint)

/** The commands of `obsctl-relay` (SPEC 4.5). Each method only names the command; `Main` carries it out. */
@command(
  description = "Relays obs-websocket sessions from several clients to one OBS Studio",
  usage       = "obsctl-relay <command> --config relay.yml",
)
final class RelayCli:
  // The launcher fills a missing `String` option with "", so the option is an `Option` to tell absence apart.
  @command(description = "Validates the configuration file and prints what would be applied")
  def check(
    @option(prefix = "--config", description = "The relay's configuration file, relay.yml")
    config: Option[String]
  ): Either[String, RelayCommand] =
    config.map(file => RelayCommand.Check(configFile = Path.of(file))).toRight("check needs --config <relay.yml>")

  @command(description = "Runs the relay until it is told to stop")
  def run(
    @option(prefix = "--config", description = "The relay's configuration file, relay.yml")
    config: Option[String]
  ): Either[String, RelayCommand] =
    config.map(file => RelayCommand.Run(configFile = Path.of(file))).toRight("run needs --config <relay.yml>")

  @command(
    description = "Prints the fingerprint and expiry date of a certificate",
    usage       = "obsctl-relay fingerprint <cert.pem>",
  )
  def fingerprint(
    @argument(name = "cert.pem", description = "A PEM certificate")
    certificate: Option[String]
  ): Either[String, RelayCommand] =
    // The launcher prints `--help` from this parameter. `parse` handles the command before the launcher runs it.
    val _ = certificate
    Left("fingerprint is parsed before the launcher")

  @command(
    description = "Lists, adds or removes a certificate fingerprint in relay.yml",
    usage       = "obsctl-relay cert list|add|remove --config relay.yml",
  )
  def cert(): Either[String, RelayCommand] =
    Left("cert needs list, add or remove")

object RelayCli:
  private val NoCommand = "no command given; see obsctl-relay --help"

  /** `Right(None)` when only the help was asked for and shown. */
  def parse(args: Seq[String]): Either[String, Option[RelayCommand]] =
    args.headOption match
      case None                                                          => Left(NoCommand)
      case Some("fingerprint") if CertificateArguments.asksForHelp(args) => launch(args = args)
      case Some("fingerprint")                => CertificateArguments.parseFingerprint(args = args.tail).map(Some(_))
      case Some("cert") if bareCertHelp(args) => launch(args = args)
      case Some("cert") if CertificateArguments.asksForHelp(args) =>
        Right(Some(RelayCommand.Help(text = CertificateArguments.help(args = args))))
      case Some("cert") => CertificateArguments.parseCert(args = args.tail).map(Some(_))
      case Some(_)      => checked(args)

  private def bareCertHelp(args: Seq[String]): Boolean = args match
    case Seq("cert", "-h" | "--help") => true
    case _                            => false

  private def checked(args: Seq[String]): Either[String, Option[RelayCommand]] =
    CommandArguments.firstUnexpected(args = args) match
      case Some(argument) => Left(s"unexpected argument '$argument'; see obsctl-relay --help")
      case None           => launch(args = args)

  private def launch(args: Seq[String]): Either[String, Option[RelayCommand]] =
    // The launcher reports an unknown command or a malformed value by throwing.
    try
      val result = Launcher.of[RelayCli].execute(args = args)
      result.executedMethod match
        case _ if result.showedHelp                 => Right(None)
        case Some((_, Right(parsed: RelayCommand))) => Right(Some(parsed))
        case Some((_, Left(problem: String)))       => Left(problem)
        case _                                      => Left(NoCommand)
    catch case e: IllegalArgumentException => Left(e.getMessage)
