package com.worxbend.obsctl.agent.domain

import com.worxbend.obsctl.kernel.CertificateFingerprint

/** One open WebSocket to the relay. */
trait GatewayLink:
  def send(frame: String): Unit

  /** Bytes `send` has handed to the socket and the peer has not taken yet. */
  def queuedBytes: Long

  def close(code: Int, reason: String): Unit

  /** The relay certificate on this connection. Absent when the dialer has no TLS session to read (rule 6 of SPEC 4.3). */
  def relayFingerprint: Option[CertificateFingerprint] = None
