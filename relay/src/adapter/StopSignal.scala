package com.worxbend.obsctl.relay.adapter

import java.util.concurrent.CountDownLatch

/** Tells `run` to stop, and lets whoever told it wait until the command has finished. */
final class StopSignal:
  private val requested = CountDownLatch(1)
  private val finished  = CountDownLatch(1)

  def request(): Unit = requested.countDown()

  def awaitRequest(): Unit = requested.await()

  def markFinished(): Unit = finished.countDown()

  def awaitFinished(): Unit = finished.await()

object StopSignal:
  /** Requested when the JVM begins to terminate (SIGTERM, SIGINT); the JVM then waits until the command finished, so
    * the listeners are stopped before it exits.
    */
  def onTermination(): StopSignal =
    val signal = StopSignal()
    Runtime.getRuntime.addShutdownHook(Thread.ofPlatform().unstarted { () =>
      signal.request()
      signal.awaitFinished()
    })
    signal
