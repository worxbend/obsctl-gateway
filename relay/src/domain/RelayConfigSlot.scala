package com.worxbend.obsctl.relay.domain

/** The snapshot a reload swaps. `current` is the snapshot `replace` last installed. */
trait RelayConfigSlot extends RelayConfigSource:
  def replace(config: RelayConfig): Unit
