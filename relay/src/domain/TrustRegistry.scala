package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.kernel.CertificateFingerprint

/** Who a caller on the TLS door is, judged by its certificate fingerprint alone. */
enum CallerRole:
  case Agent
  case Client(name: String)

/** The one place that decides which role, if any, a fingerprint has; handlers never compare fingerprints themselves. */
trait TrustRegistry:
  def roleOf(fingerprint: CertificateFingerprint): Option[CallerRole]
