package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.kernel.CertificateFingerprint

/** Why a TLS-door client upgrade is refused before the password handshake. Each answer is 403. */
enum TlsClientRefusal:
  case UnreadableCertificate(error: CertificateHeaderError)
  case NotAClient(fingerprint: CertificateFingerprint)

  def message: String = this match
    case UnreadableCertificate(error) => error.message
    case NotAClient(fingerprint)      => s"${fingerprint.canonical} is not a client certificate"
