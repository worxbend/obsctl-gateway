package com.worxbend.obsctl.agent.application

import com.worxbend.obsctl.agent.domain.{AgentCloseCode, ObsConnector, ObsFrameSink, ObsPipe, ObsSight}
import com.worxbend.obsctl.protocol.tunnel.ObsStatus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.util.control.NonFatal
import wvlet.uni.log.LogSupport

/** One light OBS connection for reachability and versions (SPEC 4.3). It reports each change and reconnects with the
  * same capped backoff as the relay. A second `stop` does nothing.
  */
final class ObsMonitor(obs: ObsConnector, schedule: ReconnectSchedule, report: ObsStatus => Unit) extends LogSupport:
  private val stopping = AtomicBoolean(false)
  private val worker   = AtomicReference[Option[Thread]](None)
  private val pipe     = AtomicReference[Option[ObsPipe]](None)
  private val done     = AtomicReference(new CountDownLatch(1))

  def start(): Unit =
    val thread = Thread.ofVirtual().name("obs-monitor").unstarted(() => loop())
    if worker.compareAndSet(None, Some(thread)) then thread.start()

  def stop(): Unit =
    stopping.set(true)
    pipe.getAndSet(None).foreach(_.close(code = AgentCloseCode.GoingAway, reason = "agent stopping"))
    worker.getAndSet(None).foreach(_.interrupt())

  private def loop(): Unit =
    while !stopping.get() do
      try ReconnectSchedule.attempts(schedule = schedule).run(openOnce())
      catch
        case _: ReconnectSchedule.Stopped | _: InterruptedException => ()
        case NonFatal(error)                                        =>
          warn(s"the OBS monitor stopped: ${error.getMessage}")

  private def openOnce(): Unit =
    if stopping.get() then throw ReconnectSchedule.Stopped()
    val gate = new CountDownLatch(1)
    done.set(gate)
    obs.watch(sink = Frames) match
      case Left(_)      => lost(status = ObsConnector.Unreachable)
      case Right(sight) => hold(sight = sight, gate = gate)

  private def hold(sight: ObsSight, gate: CountDownLatch): Unit =
    pipe.set(Some(sight.pipe))
    if stopping.get() then abandon(pipe = sight.pipe)
    else
      report(sight.status)
      gate.await()
      pipe.set(None)
      lost(status = ObsConnector.Unreachable)

  private def abandon(pipe: ObsPipe): Unit =
    pipe.close(code = AgentCloseCode.GoingAway, reason = "agent stopping")
    this.pipe.set(None)
    throw ReconnectSchedule.Stopped()

  private def lost(status: ObsStatus): Unit =
    report(status)
    if stopping.get() then throw ReconnectSchedule.Stopped() else throw ReconnectSchedule.Lost()

  private object Frames extends ObsFrameSink:
    def received(frame: String): Unit = ()

    def closed(code: Int, reason: String): Unit = done.get().countDown()
