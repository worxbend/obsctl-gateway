package com.worxbend.obsctl.relay

import com.worxbend.obsctl.relay.adapter.{
  ClientRoute,
  ConfigurationWatcher,
  ControlRoute,
  DataRoute,
  FixedRelayConfigSource,
  RelayConfigReader,
  RelayListeners,
  TlsClientRoute,
  WatchedConfigFile,
}
import com.worxbend.obsctl.relay.application.{
  ActiveRelayConfig,
  AdmitAgent,
  AdmitClient,
  AdmitData,
  AdmitTlsClient,
  AgentControl,
  AgentSessions,
  ClientHandshakes,
  ClientLockout,
  ConfigurationChanges,
  CurrentTrustRegistry,
  DescribeConfiguration,
  SessionLog,
}
import com.worxbend.obsctl.relay.domain.{
  AgentPresence,
  ControlEvents,
  OpenClients,
  PlainDoor,
  RelayConfig,
  RelayConfigSlot,
  RelayConfigSource,
  SessionCapacity,
  SessionOpener,
  TrustRegistry,
}
import java.nio.file.Path
import java.security.SecureRandom
import java.time.{Clock, Duration}
import wvlet.uni.design.Design

/** The relay's only composition root. Tests override bindings by adding a design to it. */
object RelayDesign:
  // Not a config key (SPEC 11). A minute is enough to follow a live session without a line per frame.
  private val SessionReportInterval = Duration.ofSeconds(60)

  def of(config: RelayConfig): Design =
    relay(source = FixedRelayConfigSource(config = config))

  /** Serves `config` now and replaces it when `file` or its password file changes (SPEC 4.5). */
  def watching(config: RelayConfig, file: Path, environment: Map[String, String], random: SecureRandom): Design =
    val slot = ActiveRelayConfig(initial = config)
    relay(source = slot)
      .bindInstance[RelayConfigSlot](slot)
      .bindInstance[RelayConfigReader](RelayConfigReader(environment = environment, random = random))
      .bindInstance[WatchedConfigFile](WatchedConfigFile(path = file))
      .bindSingleton[ConfigurationChanges]
      // Lazy singletons are not built at session start, so their onStart never runs.
      .bindEagerSingleton[ConfigurationWatcher]
      .onStart(_.start())
      .onShutdown(_.stop())

  private def relay(source: RelayConfigSource): Design =
    Design.newDesign
      .bindInstance[RelayConfigSource](source)
      .bindInstance[SessionLog](SessionLog(interval = SessionReportInterval, clock = Clock.systemUTC()))
      .onStart(_.start())
      .onShutdown(_.stop())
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
      .bindImpl[PlainDoor, RelayListeners]
