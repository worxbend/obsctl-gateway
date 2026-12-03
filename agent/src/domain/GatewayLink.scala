package com.worxbend.obsctl.agent.domain

/** One open WebSocket to the relay. */
trait GatewayLink:
  def send(frame: String): Unit

  /** Bytes `send` has handed to the socket and the peer has not taken yet. */
  def queuedBytes: Long

  def close(code: Int, reason: String): Unit
