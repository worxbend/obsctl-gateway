package com.worxbend.obsctl.agent

import com.worxbend.obsctl.agent.adapter.{FileRelayPins, TlsGatewayDialer, UniObsConnector}
import com.worxbend.obsctl.agent.application.{AgentSessions, ReconnectSchedule, RelayControl, SessionLog}
import com.worxbend.obsctl.agent.domain.{AgentConfig, GatewayDialer, ObsConnector, RelayPins}
import java.time.{Clock, Duration}
import scala.concurrent.duration.DurationInt
import wvlet.uni.design.Design

/** The agent's only composition root. Tests and the one-JVM stack pass their own dialer. Tests override other bindings
  * by adding a design to it.
  */
object AgentDesign:
  /** Bounds each OBS connect and handshake; the relay's default budget for opening a session (SPEC 4.5). */
  private val ObsTimeout = 2.seconds

  // Not a config key (SPEC 11). A minute is enough to follow a live session without a line per frame.
  private val SessionReportInterval = Duration.ofSeconds(60)

  def of(config: AgentConfig, gateway: GatewayDialer): Design =
    val pins = openPins(config)
    // Before `run` starts the session, so the context is in place even if the first connection is the OBS probe (F17).
    attach(dialer = gateway, pins = pins)
    Design.newDesign
      .bindInstance[ObsConnector](
        UniObsConnector(url = config.obs.url, password = config.obs.password, timeout = ObsTimeout)
      )
      .bindInstance[GatewayDialer](gateway)
      .onStart(dialer => attach(dialer = dialer, pins = pins))
      .bindInstance[RelayPins](pins)
      .onStart(held => held.start())
      .onShutdown(held => held.stop())
      .bindInstance[ReconnectSchedule](ReconnectSchedule.Steady)
      .bindInstance[SessionLog](SessionLog(interval = SessionReportInterval, clock = Clock.systemUTC()))
      .onStart(_.start())
      .onShutdown(_.stop())
      .bindSingleton[AgentSessions]
      .onShutdown(_.stopAll())
      .bindSingleton[RelayControl]
      .onShutdown(_.disconnect())

  private def openPins(config: AgentConfig): FileRelayPins =
    FileRelayPins
      .open(directory = config.directory, seed = config.gateway.certificates)
      .fold(error => throw IllegalStateException(error.message), identity)

  /** The pinning context is installed when the session starts, before `run`'s body dials or probes OBS (F17). */
  private def attach(dialer: GatewayDialer, pins: RelayPins): Unit = dialer match
    case tls: TlsGatewayDialer => tls.attach(pins = () => pins.current)
    case _                     => ()
