package com.worxbend.obsctl.protocol.tunnel

import com.worxbend.obsctl.kernel.CertificateFingerprint
import wvlet.uni.weaver.Weaver

/** Control messages from the agent to the relay. On the wire each is a JSON object whose `@type` is the case name. */
enum AgentMessage derives Weaver:
  case AgentHello(protocolVersion: Int, agentVersion: String, obs: ObsStatus)
  case ObsStatusChanged(obs: ObsStatus)
  case SessionReady(sessionId: SessionId, negotiatedRpcVersion: Int)

  /** A paired session's OBS connection ended. `code` is OBS's close code, absent when OBS sent none (SPEC 4.3 rule 9).
    */
  case SessionEnded(sessionId: SessionId, code: Option[Int], reason: String)
  case SessionFailed(sessionId: SessionId, reason: SessionFailure)
  case TrustAck(gatewayCertificates: Set[CertificateFingerprint])
  case Heartbeat

  def toJson: String = ControlCodec.encode[AgentMessage](message = this)

object AgentMessage:
  def fromJson(text: String): Either[ControlDecodeError, AgentMessage] = ControlCodec.decode[AgentMessage](text = text)

/** Why the agent could not open a session's OBS connection. */
enum SessionFailure derives Weaver:
  case ObsUnreachable, ObsAuthFailed, ObsRejected, Timeout, Internal
