package com.worxbend.obsctl.agent.domain

/** What the client asked for in its Identify; the agent identifies to OBS with exactly these (SPEC 4.2 rule 5). An
  * absent `eventSubscriptions` stays absent, so OBS applies its own default (SPEC 4.3 rule 4).
  */
final case class ObsSessionRequest(rpcVersion: Int, eventSubscriptions: Option[Long])
