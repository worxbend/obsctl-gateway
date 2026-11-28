package com.worxbend.obsctl.testkit

/** A frame a client sent to the fake, in arrival order; `connection` numbers the connections from 1. */
final case class ReceivedFrame(connection: Int, text: String)
