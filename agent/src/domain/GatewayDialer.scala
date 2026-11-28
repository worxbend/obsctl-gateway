package com.worxbend.obsctl.agent.domain

/** The agent's way to the relay's TLS door (SPEC 4.3). The implementation presents the agent's identity and accepts
  * only a relay certificate in the pin set; the code above it sees plain WebSocket frames.
  */
trait GatewayDialer:
  /** Opens a WebSocket to `route` on the relay, with `headers` added to the upgrade request; the data channel names its
    * session in one. Every frame and the close that follow go to `sink`.
    */
  def dial(route: String, headers: Map[String, String], sink: GatewayFrameSink): Either[GatewayUnreachable, GatewayLink]

/** Why no WebSocket to the relay was opened; `detail` is for the operator. */
final case class GatewayUnreachable(detail: String)
