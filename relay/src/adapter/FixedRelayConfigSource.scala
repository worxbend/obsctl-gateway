package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.relay.domain.{RelayConfig, RelayConfigSource}

/** Serves the snapshot read at start for the life of the process. */
final class FixedRelayConfigSource(config: RelayConfig) extends RelayConfigSource:
  def current: RelayConfig = config
