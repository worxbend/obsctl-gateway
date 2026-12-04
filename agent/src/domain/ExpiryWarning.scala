package com.worxbend.obsctl.agent.domain

import com.worxbend.obsctl.kernel.CertificateFingerprint
import java.time.{Duration, Instant}

/** Whose certificate is nearing expiry (R11). */
enum CertificateKind:
  case Relay
  case Identity

/** A warning from 30 days before a certificate expires, including one that has already expired (R11). */
object ExpiryWarning:
  val Within: Duration = Duration.ofDays(30)

  def warning(
    kind:        CertificateKind,
    fingerprint: CertificateFingerprint,
    expiresAt:   Instant,
    now:         Instant,
  ): Option[String] =
    if now.isBefore(expiresAt.minus(Within)) then None
    else Some(s"the ${role(kind)} certificate ${fingerprint.canonical} expires at $expiresAt")

  private def role(kind: CertificateKind): String = kind match
    case CertificateKind.Relay    => "relay"
    case CertificateKind.Identity => "identity"
