package com.worxbend.obsctl.relay.adapter

import java.nio.file.Path
import scala.annotation.tailrec
import wvlet.uni.cli.launcher.{command, option, Launcher}

/** A command line, parsed. */
enum RelayCommand:
  case Check(configFile: Path)
  case Run(configFile: Path)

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

object RelayCli:
  private val ConfigOption = "--config"
  private val HelpOptions  = Set("-h", "--help")
  private val NoCommand    = "no command given; see obsctl-relay --help"

  /** `Right(None)` when only the help was asked for and shown. */
  def parse(args: Seq[String]): Either[String, Option[RelayCommand]] =
    if args.isEmpty then Left(NoCommand)
    else
      firstUnexpected(arguments = afterCommand(args = args.toList)) match
        case Some(argument) => Left(s"unexpected argument '$argument'; see obsctl-relay --help")
        case None           => launch(args = args)

  private def afterCommand(args: List[String]): List[String] = args match
    case command :: rest if !command.startsWith("-") => rest
    case options                                     => options

  // The launcher drops an unknown option or an extra argument without a word, so they are found here first.
  @tailrec
  private def firstUnexpected(arguments: List[String]): Option[String] = arguments match
    case Nil                               => None
    case ConfigOption :: Nil               => None
    case ConfigOption :: _ :: rest         => firstUnexpected(arguments = rest)
    case help :: rest if HelpOptions(help) => firstUnexpected(arguments = rest)
    case argument :: _                     => Some(argument)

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
