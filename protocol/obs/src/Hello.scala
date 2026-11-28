package com.worxbend.obsctl.protocol.obs

/** The first message of a session (op 0), from server to client. */
final case class Hello(
  obsStudioVersion:    String,
  obsWebSocketVersion: String,
  rpcVersion:          Int,
  authentication:      Option[AuthenticationParameters],
)

object Hello:
  /** `obsStudioVersion` of a Hello that did not carry one; such a Hello is also written without it. The field stays a
    * `String` because callers already build Hellos with one.
    */
  val UnknownObsStudioVersion: String = ""
