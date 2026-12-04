package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.relay.domain.{CallerRole, CertificateHeader, TlsClientRefusal, TrustRegistry}

/** Decides from the edge's certificate header whether a TLS-door caller is listed under `clients` (SPEC 4.2 rule 1,
  * 4.4). The agent's fingerprint is not a client.
  */
final class AdmitTlsClient(trust: TrustRegistry):
  def apply(certificateHeader: Seq[String]): Either[TlsClientRefusal, CertificateFingerprint] =
    for
      fingerprint <- CertificateHeader
                       .parse(values = certificateHeader)
                       .left
                       .map(error => TlsClientRefusal.UnreadableCertificate(error = error))
      _ <- Either.cond(
             isClient(fingerprint = fingerprint),
             (),
             TlsClientRefusal.NotAClient(fingerprint = fingerprint),
           )
    yield fingerprint

  private def isClient(fingerprint: CertificateFingerprint): Boolean =
    trust.roleOf(fingerprint = fingerprint) match
      case Some(CallerRole.Client(_)) => true
      case _                          => false
