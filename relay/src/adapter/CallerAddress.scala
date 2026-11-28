package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.protocol.tunnel.TunnelProtocol
import wvlet.uni.http.Request

/** The caller's address as the edge passes it on; without the header the caller is keyed as `direct` (SPEC 4.4). */
private[adapter] object CallerAddress:
  def of(request: Request): String = request.header(TunnelProtocol.Headers.ClientAddr).getOrElse("direct")
