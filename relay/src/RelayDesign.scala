package com.worxbend.obsctl.relay

import com.worxbend.obsctl.relay.adapter.FixedRelayConfigSource
import com.worxbend.obsctl.relay.application.{CurrentTrustRegistry, DescribeConfiguration}
import com.worxbend.obsctl.relay.domain.{RelayConfig, RelayConfigSource, TrustRegistry}
import wvlet.uni.design.Design

/** The relay's only composition root. Tests override bindings by adding a design to it. */
object RelayDesign:
  def of(config: RelayConfig): Design =
    Design.newDesign
      .bindInstance[RelayConfigSource](FixedRelayConfigSource(config = config))
      .bindImpl[TrustRegistry, CurrentTrustRegistry]
      .bindSingleton[DescribeConfiguration]
