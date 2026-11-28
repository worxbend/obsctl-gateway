package com.worxbend.obsctl.relay.domain

/** A client whose Identify passed: what the upstream OBS session is opened with (SPEC 4.2 rule 5, 4.3 rule 4). */
final case class IdentifiedClient(rpcVersion: Int, eventSubscriptions: Option[Long])
