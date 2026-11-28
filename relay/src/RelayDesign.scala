package com.worxbend.obsctl.relay

import com.worxbend.obsctl.relay.adapter.{
  ClientRoute,
  ControlRoute,
  FixedRelayConfigSource,
  NoSessionOpener,
  RelayListeners,
}
import com.worxbend.obsctl.relay.application.{
  AdmitAgent,
  AdmitClient,
  AgentControl,
  ClientHandshakes,
  CurrentTrustRegistry,
  DescribeConfiguration,
}
import com.worxbend.obsctl.relay.domain.{AgentPresence, RelayConfig, RelayConfigSource, SessionOpener, TrustRegistry}
import java.security.SecureRandom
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
      .bindInstance[SecureRandom](SecureRandom())
      .bindImpl[SessionOpener, NoSessionOpener]
      .bindSingleton[AdmitClient]
      .bindSingleton[ClientHandshakes]
      .bindSingleton[ClientRoute]
      .bindSingleton[RelayListeners]
      .onStart(_.start())
      .onShutdown(_.stop())
