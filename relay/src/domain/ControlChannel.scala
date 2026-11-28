package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.protocol.tunnel.RelayMessage

/** One open control channel from the agent. Two values are the same channel exactly when they are equal. */
trait ControlChannel:
  def send(message: RelayMessage): Unit

  /** Returns at once; the socket may take up to the write timeout to close (F19). */
  def close(code: Int, reason: String): Unit
