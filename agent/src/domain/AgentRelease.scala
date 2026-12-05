package com.worxbend.obsctl.agent.domain

/** The release this agent belongs to, sent in `AgentHello.agentVersion`. */
object AgentRelease:
  // `agent/package.mill` writes `BuildVersion` from `agentVersion`. This file holds no second copy.
  val Version: String = BuildVersion.Text
