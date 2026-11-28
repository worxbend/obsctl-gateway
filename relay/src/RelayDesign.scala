package com.worxbend.obsctl.relay

import com.worxbend.obsctl.relay.adapter.{ControlRoute, FixedRelayConfigSource, RelayListeners}
import com.worxbend.obsctl.relay.application.{AdmitAgent, AgentControl, CurrentTrustRegistry, DescribeConfiguration}
import com.worxbend.obsctl.relay.domain.{AgentPresence, RelayConfig, RelayConfigSource, TrustRegistry}
import wvlet.uni.design.Design

/** The relay's only composition root. Tests override bindings by adding a design to it. */
object RelayDesign:
  def of(config: RelayConfig): Design =
    Design.newDesign
      .bindInstance[RelayConfigSource](FixedRelayConfigSource(config = config))
      .bindImpl[TrustRegistry, CurrentTrustRegistry]
      .bindSingleton[DescribeConfiguration]
      .bindSingleton[AgentControl]
      .bindImpl[AgentPresence, AgentControl]
      .bindSingleton[AdmitAgent]
      .bindSingleton[ControlRoute]
      .bindSingleton[RelayListeners]
      .onStart(_.start())
      .onShutdown(_.stop())
