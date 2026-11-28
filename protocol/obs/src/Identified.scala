package com.worxbend.obsctl.protocol.obs

/** The server's acceptance of an Identify (op 2). */
final case class Identified(negotiatedRpcVersion: Int)
