package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.domain.{GatewayDialer, GatewayFrameSink, GatewayLink, GatewayUnreachable}

/** What the binary dials with until the TLS dialer of T3.6 exists: every dial fails, saying why. */
object NoGatewayDialer extends GatewayDialer:
  def dial(
    route:   String,
    headers: Map[String, String],
    sink:    GatewayFrameSink,
  ): Either[GatewayUnreachable, GatewayLink] =
    Left(GatewayUnreachable(detail = "this build cannot dial the relay's TLS door yet"))
