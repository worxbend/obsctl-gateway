package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.protocol.tunnel.SessionId

/** Why a caller may not open the data route; each is answered before the upgrade (SPEC 4.3). */
enum DataRefusal:
  case NotTheAgent(refusal: AgentRefusal)

  /** The session header is missing, repeated or not a session id. */
  case UnreadableSession

  /** No session with this id waits for its channel: it never existed, is paired already or has ended. */
  case NoWaitingSession(sessionId: SessionId)

  def message: String = this match
    case NotTheAgent(refusal)        => refusal.message
    case UnreadableSession           => "the session header does not hold one session id"
    case NoWaitingSession(sessionId) => s"no session ${sessionId.text} waits for its data channel"
