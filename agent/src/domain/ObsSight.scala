package com.worxbend.obsctl.agent.domain

import com.worxbend.obsctl.protocol.tunnel.ObsStatus

/** A monitor connection that has passed Identified, plus the versions Hello carried. */
final case class ObsSight(status: ObsStatus, pipe: ObsPipe)
