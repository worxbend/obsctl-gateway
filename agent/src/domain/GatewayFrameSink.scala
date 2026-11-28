package com.worxbend.obsctl.agent.domain

/** Receives what one WebSocket to the relay delivers, in order, on that connection's own thread. A frame can arrive
  * before `dial` has returned, so each call names the link it came on.
  */
trait GatewayFrameSink:
  def received(link: GatewayLink, frame: String): Unit

  def receivedBinary(link: GatewayLink): Unit

  /** Called once, whichever side closed. */
  def closed(code: Int, reason: String): Unit
