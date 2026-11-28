package com.worxbend.obsctl.protocol.tunnel

import com.worxbend.obsctl.kernel.CertificateFingerprint

object TunnelFixtures:
  val sessionIdText: String = "0123456789abcdef0123456789abcdef"
  val sessionId: SessionId  = SessionId.parse(sessionIdText).getOrElse(sys.error("fixture session id"))

  val relayCertificate: CertificateFingerprint     = fingerprint(digit = "3")
  val nextRelayCertificate: CertificateFingerprint = fingerprint(digit = "7")

  val reachable: ObsStatus = ObsStatus(
    reachable           = true,
    obsStudioVersion    = Some("32.0.2"),
    obsWebSocketVersion = Some("5.6.3"),
    rpcVersion          = Some(1),
  )

  val neverReached: ObsStatus = ObsStatus(
    reachable           = false,
    obsStudioVersion    = None,
    obsWebSocketVersion = None,
    rpcVersion          = None,
  )

  private def fingerprint(digit: String): CertificateFingerprint =
    CertificateFingerprint.parse(s"sha256:${digit * 64}").getOrElse(sys.error("fixture fingerprint"))
