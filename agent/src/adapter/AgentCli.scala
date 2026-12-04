package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.kernel.{CertificateFingerprint, CommandArguments}
import java.nio.file.Path
import scala.annotation.tailrec
import wvlet.uni.cli.launcher.{argument, command, option, Launcher}

/** A command line, parsed. */
enum AgentCommand:
  case Run(configFile: Path)
  case TrustAdd(configFile: Path, fingerprint: CertificateFingerprint)
  case TrustReplace(configFile: Path, fingerprint: CertificateFingerprint)

/** The commands of `obsctl-agent` (SPEC 4.5). Each method only names the command; `Main` carries it out.
  *
  * `trust` is parsed here. The shared argument check allows only `--config`, and a pin is not a config value.
  */
@command(
  description = "Connects the local OBS Studio to an obsctl-gateway relay",
  usage       = "obsctl-agent <command> --config config.yml",
)
final class AgentCli:
  // The launcher fills a missing `String` option with "", so the option is an `Option` to tell absence apart.
  @command(description = "Runs the agent until it is told to stop")
  def run(
    @option(prefix = "--config", description = "The agent's configuration file, config.yml")
    config: Option[String]
  ): Either[String, AgentCommand] =
    config.map(file => AgentCommand.Run(configFile = Path.of(file))).toRight("run needs --config <config.yml>")

  @command(
    description = "Adds one relay pin to trust.yml. --replace makes that pin the whole set",
    usage       = "obsctl-agent trust [--replace] <fingerprint> --config config.yml",
  )
  def trust(
    @option(prefix = "--config", description = "The agent's configuration file, config.yml")
    config: Option[String],
    @argument(name = "fingerprint", description = "The relay certificate fingerprint to pin")
    fingerprint: Option[String],
  ): Either[String, AgentCommand] =
    // The launcher prints `--help` from these parameters. `parse` handles the command before the launcher runs it.
    val _ = (config, fingerprint)
    Left("trust is parsed before the launcher")

object AgentCli:
  private val NoCommand = "no command given; see obsctl-agent --help"
  private val Trust     = "trust"
  private val Help      = Set("-h", "--help")

  /** `Right(None)` when only the help was asked for and shown. */
  def parse(args: Seq[String]): Either[String, Option[AgentCommand]] =
    args.headOption match
      case None                                            => Left(NoCommand)
      case Some(Trust) if !args.tail.exists(Help.contains) => TrustArguments.parse(args = args.tail).map(Some(_))
      case Some(_)                                         => checked(args)

  private def checked(args: Seq[String]): Either[String, Option[AgentCommand]] =
    CommandArguments.firstUnexpected(args = args) match
      case Some(argument) => Left(s"unexpected argument '$argument'; see obsctl-agent --help")
      case None           => launch(args = args)

  private def launch(args: Seq[String]): Either[String, Option[AgentCommand]] =
    // The launcher reports an unknown command or a malformed value by throwing.
    try
      val result = Launcher.of[AgentCli].execute(args = args)
      result.executedMethod match
        case _ if result.showedHelp                 => Right(None)
        case Some((_, Right(parsed: AgentCommand))) => Right(Some(parsed))
        case Some((_, Left(problem: String)))       => Left(problem)
        case _                                      => Left(NoCommand)
    catch case e: IllegalArgumentException => Left(e.getMessage)

/** `trust [--replace] <fingerprint> --config <config.yml>`, in any order. */
private object TrustArguments:
  private val ConfigOption  = "--config"
  private val ReplaceOption = "--replace"

  private enum Mode:
    case Add
    case Replace

  def parse(args: Seq[String]): Either[String, AgentCommand] =
    collect(remaining = args.toList, mode = Mode.Add, config = None, fingerprint = None)

  @tailrec
  private def collect(
    remaining:   List[String],
    mode:        Mode,
    config:      Option[Path],
    fingerprint: Option[String],
  ): Either[String, AgentCommand] =
    remaining match
      case Nil                                        => finish(mode = mode, config = config, fingerprint = fingerprint)
      case ConfigOption :: Nil                        => Left("trust needs --config <config.yml>")
      case ConfigOption :: _ :: _ if config.isDefined =>
        Left("unexpected argument '--config'; see obsctl-agent trust --help")
      case ConfigOption :: value :: _ if value.startsWith("-") =>
        Left(s"unexpected argument '$value'; see obsctl-agent trust --help")
      case ConfigOption :: value :: rest =>
        collect(remaining = rest, mode = mode, config = Some(Path.of(value)), fingerprint = fingerprint)
      case ReplaceOption :: _ if mode == Mode.Replace =>
        Left("unexpected argument '--replace'; see obsctl-agent trust --help")
      case ReplaceOption :: rest =>
        collect(remaining = rest, mode = Mode.Replace, config = config, fingerprint = fingerprint)
      case flag :: _ if flag.startsWith("-") =>
        Left(s"unexpected argument '$flag'; see obsctl-agent trust --help")
      case value :: _ if fingerprint.isDefined =>
        Left(s"unexpected argument '$value'; see obsctl-agent trust --help")
      case value :: rest =>
        collect(remaining = rest, mode = mode, config = config, fingerprint = Some(value))

  private def finish(mode: Mode, config: Option[Path], fingerprint: Option[String]): Either[String, AgentCommand] =
    config match
      case None       => Left("trust needs --config <config.yml>")
      case Some(file) =>
        fingerprint match
          case None       => Left("trust needs a fingerprint")
          case Some(text) => command(mode = mode, file = file, text = text)

  private def command(mode: Mode, file: Path, text: String): Either[String, AgentCommand] =
    CertificateFingerprint.parse(text = text).left.map(_.message).map { fingerprint =>
      mode match
        case Mode.Add     => AgentCommand.TrustAdd(configFile = file, fingerprint = fingerprint)
        case Mode.Replace => AgentCommand.TrustReplace(configFile = file, fingerprint = fingerprint)
    }
