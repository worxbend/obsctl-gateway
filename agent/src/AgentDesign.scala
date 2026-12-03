package com.worxbend.obsctl.agent

import com.worxbend.obsctl.agent.adapter.UniObsConnector
import com.worxbend.obsctl.agent.application.{AgentSessions, ReconnectSchedule, RelayControl}
import com.worxbend.obsctl.agent.domain.{AgentConfig, GatewayDialer, ObsConnector}
import scala.concurrent.duration.DurationInt
import wvlet.uni.design.Design

/** The agent's only composition root. The dialer is a parameter because the TLS one arrives with T3.6; tests and the
  * one-JVM stack pass their own. Tests override other bindings by adding a design to it.
  */
object AgentDesign:
  /** Bounds each OBS connect and handshake; the relay's default budget for opening a session (SPEC 4.5). */
  private val ObsTimeout = 2.seconds

  def of(config: AgentConfig, gateway: GatewayDialer): Design =
    Design.newDesign
      .bindInstance[ObsConnector](
        UniObsConnector(url = config.obs.url, password = config.obs.password, timeout = ObsTimeout)
      )
      .bindInstance[GatewayDialer](gateway)
      .bindInstance[ReconnectSchedule](ReconnectSchedule.Steady)
      .bindSingleton[AgentSessions]
      .onShutdown(_.stopAll())
      .bindSingleton[RelayControl]
      .onShutdown(_.disconnect())
