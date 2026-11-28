package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.relay.domain.{AgentRefusal, CallerRole, CertificateHeader, TrustRegistry}

/** Decides from the edge's certificate header whether a caller is the agent (SPEC 4.3, 4.4). */
final class AdmitAgent(trust: TrustRegistry):
  def apply(certificateHeader: Seq[String]): Either[AgentRefusal, CertificateFingerprint] =
    for
      fingerprint <- CertificateHeader
                       .parse(values = certificateHeader)
                       .left
                       .map(error => AgentRefusal.UnreadableCertificate(error = error))
      _ <- Either.cond(
             trust.roleOf(fingerprint = fingerprint).contains(CallerRole.Agent),
             (),
             AgentRefusal.NotTheAgent(fingerprint = fingerprint),
           )
    yield fingerprint
