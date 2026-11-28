package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.relay.domain.{CallerRole, RelayConfigSource, TrustRegistry}

/** Answers from the snapshot current at each call, so a removed certificate stops counting at the next reload. */
final class CurrentTrustRegistry(configuration: RelayConfigSource) extends TrustRegistry:
  def roleOf(fingerprint: CertificateFingerprint): Option[CallerRole] =
    configuration.current.trust.roleOf(fingerprint = fingerprint)
