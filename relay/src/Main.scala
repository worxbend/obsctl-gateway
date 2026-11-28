package com.worxbend.obsctl.relay

import com.worxbend.obsctl.relay.adapter.{RelayCli, RelayCommand, RelayConfigReader}
import com.worxbend.obsctl.relay.application.DescribeConfiguration
import java.io.PrintStream
import java.nio.file.Path
import java.security.SecureRandom

/** `obsctl-relay`: command line, then configuration, then the `Design`, then the command. */
object Main:
  private val Succeeded            = 0
  private val InvalidConfiguration = 1
  private val UsageError           = 2

  def main(args: Array[String]): Unit =
    sys.exit(run(args = args.toSeq, environment = sys.env, out = System.out, err = System.err))

  /** Returns the process exit code. */
  def run(args: Seq[String], environment: Map[String, String], out: PrintStream, err: PrintStream): Int =
    RelayCli.parse(args = args) match
      case Left(problem) =>
        err.println(problem)
        UsageError
      case Right(None)                                 => Succeeded
      case Right(Some(RelayCommand.Check(configFile))) =>
        check(configFile = configFile, environment = environment, out = out, err = err)

  private def check(configFile: Path, environment: Map[String, String], out: PrintStream, err: PrintStream): Int =
    RelayConfigReader(environment = environment, random = SecureRandom()).read(file = configFile) match
      case Left(error) =>
        err.println(s"$configFile: ${error.message}")
        InvalidConfiguration
      case Right(config) =>
        val summary = RelayDesign.of(config = config).run((describe: DescribeConfiguration) => describe.summary)
        out.println(s"$configFile is valid; it applies:")
        summary.foreach(line => out.println(line))
        Succeeded
