package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.protocol.tunnel.ObsStatus

/** Whether the agent holds a control channel that has said `AgentHello`, and what it last reported about OBS. */
enum AgentStatus:
  case Offline
  case Online(obs: ObsStatus)

/** Where the client handshake reads whether the agent and OBS are there (SPEC 4.2 rules 2 and 3). */
trait AgentPresence:
  def status: AgentStatus
