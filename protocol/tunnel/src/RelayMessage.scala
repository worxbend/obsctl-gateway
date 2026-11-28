package com.worxbend.obsctl.protocol.tunnel

import com.worxbend.obsctl.kernel.CertificateFingerprint
import wvlet.uni.weaver.Weaver

/** Control messages from the relay to the agent. On the wire each is a JSON object whose `@type` is the case name. */
enum RelayMessage derives Weaver:
  case Welcome(limits: Limits, gatewayCertificates: Set[CertificateFingerprint])

  /** No `eventSubscriptions` when the client's Identify had none (rule 4 of SPEC 4.3). A 64-bit mask, as in Identify. */
  case OpenSession(sessionId: SessionId, rpcVersion: Int, eventSubscriptions: Option[Long])
  case CancelSession(sessionId: SessionId)
  case TrustUpdate(gatewayCertificates: Set[CertificateFingerprint])
  case HeartbeatAck
  case Shutdown(reason: ShutdownReason)

  def toJson: String = ControlCodec.encode[RelayMessage](message = this)

object RelayMessage:
  def fromJson(text: String): Either[ControlDecodeError, RelayMessage] = ControlCodec.decode[RelayMessage](text = text)

enum ShutdownReason derives Weaver:
  case Draining
