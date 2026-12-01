package com.worxbend.obsctl.relay.domain

/** The client sockets that count as sessions from the moment their upgrade is accepted (SPEC 4.2 rule 7). */
trait OpenClients:
  /** Closes every one of them. A session that has not sent Identify is included. */
  def closeAll(code: Int, reason: String): Unit
