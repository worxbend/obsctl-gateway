package com.worxbend.obsctl.relay.domain

/** The slot reserved at the upgrade. `release` is idempotent. `adopt` runs once the socket exists. `identified`
  * runs once Identified has been sent.
  */
trait SessionPermit:
  def adopt(): Unit

  def identified(): Unit

  def release(): Unit

/** Hands out client slots before the WebSocket exists. The counts are read on each upgrade, because Uni's own
  * connection cap is fixed when the listener starts (F21).
  */
trait SessionCapacity:
  def tryReserve(): Either[ClientRefusal, SessionPermit]
