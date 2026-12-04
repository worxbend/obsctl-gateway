package com.worxbend.obsctl.relay

import com.worxbend.obsctl.relay.adapter.{
  ClientRoute,
  ControlRoute,
  DataRoute,
  FixedRelayConfigSource,
  RelayListeners,
  TlsClientRoute,
}
import com.worxbend.obsctl.relay.application.{
  AdmitAgent,
  AdmitClient,
  AdmitData,
  AdmitTlsClient,
  AgentControl,
  AgentSessions,
  ClientHandshakes,
  ClientLockout,
  CurrentTrustRegistry,
  DescribeConfiguration,
}
import com.worxbend.obsctl.relay.domain.{
  AgentPresence,
  ControlEvents,
  OpenClients,
  RelayConfig,
  RelayConfigSource,
  SessionCapacity,
  SessionOpener,
  TrustRegistry,
}
import java.security.SecureRandom
import wvlet.uni.design.Design

/** The relay's only composition root. Tests override bindings by adding a design to it. */
object RelayDesign:
  def of(config: RelayConfig): Design =
    Design.newDesign
      .bindInstance[RelayConfigSource](FixedRelayConfigSource(config = config))
      .bindImpl[TrustRegistry, CurrentTrustRegistry]
      .bindSingleton[DescribeConfiguration]
      .bindInstance[SecureRandom](SecureRandom())
      .bindSingleton[AgentSessions]
      .bindImpl[ControlEvents, AgentSessions]
      .bindImpl[SessionOpener, AgentSessions]
      .bindSingleton[AgentControl]
      .bindImpl[AgentPresence, AgentControl]
      .bindSingleton[AdmitAgent]
      .bindSingleton[ControlRoute]
      .bindSingleton[AdmitData]
      .bindSingleton[DataRoute]
      .bindSingleton[ClientLockout]
      .bindSingleton[ClientHandshakes]
      .bindImpl[OpenClients, ClientHandshakes]
      .bindImpl[SessionCapacity, ClientHandshakes]
      .bindSingleton[AdmitClient]
      .bindSingleton[AdmitTlsClient]
      .bindSingleton[ClientRoute]
      .bindSingleton[TlsClientRoute]
      .bindSingleton[RelayListeners]
      .onStart(_.start())
      .onShutdown(_.stop())
