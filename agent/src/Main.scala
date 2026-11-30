package com.worxbend.obsctl.agent

import com.worxbend.obsctl.agent.adapter.{AgentCli, AgentCommand, AgentConfigReader, NoGatewayDialer}
import com.worxbend.obsctl.agent.application.RelayControl
import com.worxbend.obsctl.agent.domain.{AgentConfig, GatewayDialer}
import com.worxbend.obsctl.kernel.StopSignal
import java.io.PrintStream
import java.nio.file.Path

/** `obsctl-agent`: command line, then configuration, then the `Design`, then the command. */
object Main:
  private val Succeeded  = 0
  private val Failed     = 1
  private val UsageError = 2

  def main(args: Array[String]): Unit =
    val stop = StopSignal.onTermination()
    sys.exit(
      run(
        args        = args.toSeq,
        environment = sys.env,
        gateway     = NoGatewayDialer,
        out         = System.out,
        err         = System.err,
        stop        = stop,
      )
    )

  /** Returns the process exit code: 1 when the configuration is invalid or the relay cannot be reached. `run` serves
    * until `stop` is requested; every command marks `stop` finished.
    */
  def run(
    args:        Seq[String],
    environment: Map[String, String],
    gateway:     GatewayDialer,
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
          withConfig(configFile = configFile, environment = environment, err = err)(config =>
            serve(config = config, gateway = gateway, out = out, err = err, stop = stop)
          )
    finally stop.markFinished()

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
