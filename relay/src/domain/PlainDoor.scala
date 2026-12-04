package com.worxbend.obsctl.relay.domain

/** The plain listener, which a reload can stop or start without touching the TLS-side listener (SPEC 4.5). */
trait PlainDoor:
  def stopPlain(): Unit
  def startPlain(): Unit
