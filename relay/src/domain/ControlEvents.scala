package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.protocol.tunnel.{SessionFailure, SessionId}

/** What the agent's control channel tells the sessions (SPEC 4.3): which channel carries their control messages, and
  * the agent's answers to `OpenSession`.
  */
trait ControlEvents:
  /** `channel` said `AgentHello` and was welcomed; session messages go over it from now on. */
  def greeted(channel: ControlChannel): Unit

  /** `channel` closed, was refused or was replaced. */
  def lost(channel: ControlChannel): Unit

  def sessionReady(sessionId: SessionId, negotiatedRpcVersion: Int): Unit

  def sessionFailed(sessionId: SessionId, reason: SessionFailure): Unit

  /** OBS ended a paired session. `code` is absent when OBS sent no close frame (SPEC 4.3 rule 9). */
  def sessionEnded(sessionId: SessionId, code: Option[Int], reason: String): Unit
