package com.worxbend.obsctl.e2e

import java.util.concurrent.{CountDownLatch, TimeUnit}

/** Holds one agent on the edge named by `OBSCTL_STACK_ADDRESS` until SIGTERM.
  *
  * The door tests dial that edge and start nothing of their own. This process is the agent they require.
  */
object StackAgent:
  private val ReadyLine          = "stack-agent: the relay welcomed the agent"
  private val CleanupWaitSeconds = 15L

  def main(args: Array[String]): Unit =
    if args.nonEmpty then
      System.err.println("usage: StackAgent")
      sys.exit(2)
    serve() match
      case Left(problem) =>
        System.err.println(problem)
        sys.exit(1)
      case Right(_) => ()

  private def serve(): Either[String, Unit] =
    EdgeAddress.from(environment = sys.env).flatMap {
      case None          => Left(s"${EdgeAddress.Variable} is not set")
      case Some(address) => hold(address = address)
    }

  private def hold(address: EdgeAddress): Either[String, Unit] =
    val stop    = CountDownLatch(1)
    val cleaned = CountDownLatch(1)
    Runtime.getRuntime.addShutdownHook(Thread.ofPlatform().unstarted { () =>
      stop.countDown()
      cleaned.await(CleanupWaitSeconds, TimeUnit.SECONDS): Unit
    })
    val served = EdgeStack.withAttached(address = address) { _ =>
      println(ReadyLine)
      System.out.flush()
      stop.await()
    }
    cleaned.countDown()
    served.map(_ => ())
