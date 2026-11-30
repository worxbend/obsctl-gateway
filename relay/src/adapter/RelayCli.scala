package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.CommandArguments
import java.nio.file.Path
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
  private val NoCommand = "no command given; see obsctl-relay --help"

  /** `Right(None)` when only the help was asked for and shown. */
  def parse(args: Seq[String]): Either[String, Option[RelayCommand]] =
    if args.isEmpty then Left(NoCommand)
    else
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
