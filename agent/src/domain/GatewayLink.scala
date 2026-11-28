package com.worxbend.obsctl.agent.domain

/** One open WebSocket to the relay. */
trait GatewayLink:
  def send(frame: String): Unit

  def close(code: Int, reason: String): Unit
