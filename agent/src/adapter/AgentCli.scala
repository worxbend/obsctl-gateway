package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.kernel.CommandArguments
import java.nio.file.Path
import wvlet.uni.cli.launcher.{command, option, Launcher}

/** A command line, parsed. `trust` arrives with T3.6. */
enum AgentCommand:
  case Run(configFile: Path)

/** The commands of `obsctl-agent` (SPEC 4.5). Each method only names the command; `Main` carries it out. */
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

object AgentCli:
  private val NoCommand = "no command given; see obsctl-agent --help"

  /** `Right(None)` when only the help was asked for and shown. */
  def parse(args: Seq[String]): Either[String, Option[AgentCommand]] =
    if args.isEmpty then Left(NoCommand)
    else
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
