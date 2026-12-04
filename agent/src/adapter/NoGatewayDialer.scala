package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.domain.{GatewayDialer, GatewayFrameSink, GatewayLink, GatewayUnreachable}

/** A dialer that never opens a socket. Tests use it when the relay must be reported unreachable. */
object NoGatewayDialer extends GatewayDialer:
  def dial(
    route:   String,
    headers: Map[String, String],
    sink:    GatewayFrameSink,
  ): Either[GatewayUnreachable, GatewayLink] =
    Left(GatewayUnreachable(detail = "this build cannot dial the relay's TLS door yet"))
