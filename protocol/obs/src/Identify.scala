package com.worxbend.obsctl.protocol.obs

/** The client's answer to Hello (op 1). An absent `eventSubscriptions` stays absent (SPEC 4.3 rule 4). */
final case class Identify(rpcVersion: Int, authentication: Option[String], eventSubscriptions: Option[Long])
