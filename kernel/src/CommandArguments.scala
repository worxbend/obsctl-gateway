package com.worxbend.obsctl.kernel

import scala.annotation.tailrec

object CommandArguments:
  private val ConfigOption = "--config"
  private val HelpOptions  = Set("-h", "--help")

  /** The launcher drops an unknown option or an extra argument without a word, so they are found here first. */
  def firstUnexpected(args: Seq[String]): Option[String] =
    firstUnexpectedArgument(arguments = afterCommand(args = args.toList))

  private def afterCommand(args: List[String]): List[String] = args match
    case command :: rest if !command.startsWith("-") => rest
    case options                                     => options

  @tailrec
  private def firstUnexpectedArgument(arguments: List[String]): Option[String] = arguments match
    case Nil                               => None
    case ConfigOption :: Nil               => None
    case ConfigOption :: _ :: rest         => firstUnexpectedArgument(arguments = rest)
    case help :: rest if HelpOptions(help) => firstUnexpectedArgument(arguments = rest)
    case argument :: _                     => Some(argument)
