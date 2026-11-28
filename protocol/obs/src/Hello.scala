package com.worxbend.obsctl.protocol.obs

/** The first message of a session (op 0), from server to client. */
final case class Hello(
  obsStudioVersion:    String,
  obsWebSocketVersion: String,
  rpcVersion:          Int,
  authentication:      Option[AuthenticationParameters],
)
