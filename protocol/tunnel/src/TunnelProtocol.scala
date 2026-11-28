package com.worxbend.obsctl.protocol.tunnel

/** Names the relay, the agent and the edge must agree on (SPEC 4.3, 4.4). */
object TunnelProtocol:
  /** Sent in `AgentHello.protocolVersion`. */
  val Version: Int = 1

  object Routes:
    val Client: String  = "/"
    val Control: String = "/agent/v1/control"
    val Data: String    = "/agent/v1/data"
    val Health: String  = "/healthz"

  object Headers:
    /** On the data route: the `SessionId` from `OpenSession`. */
    val Session: String = "X-Obsctl-Session"

    /** Set by the edge on the TLS door to the caller's canonical certificate fingerprint. */
    val ClientCert: String = "X-Obsctl-Client-Cert"

    /** Set by the edge on both doors to the caller's IP address. */
    val ClientAddr: String = "X-Obsctl-Client-Addr"
