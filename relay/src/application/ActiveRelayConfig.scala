package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.relay.domain.{RelayConfig, RelayConfigSlot}
import java.util.concurrent.atomic.AtomicReference

/** The snapshot the process is running. A reload replaces it; readers see the new one on the next `current`. */
final class ActiveRelayConfig(initial: RelayConfig) extends RelayConfigSlot:
  private val snapshot = AtomicReference(initial)

  def current: RelayConfig = snapshot.get()

  def replace(config: RelayConfig): Unit = snapshot.set(config)
