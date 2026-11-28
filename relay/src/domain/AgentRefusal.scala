package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.kernel.CertificateFingerprint

/** Why a caller may not open an agent route; each is answered with 403 before the upgrade. */
enum AgentRefusal:
  case UnreadableCertificate(error: CertificateHeaderError)
  case NotTheAgent(fingerprint: CertificateFingerprint)

  def message: String = this match
    case UnreadableCertificate(error) => error.message
    case NotTheAgent(fingerprint)     => s"${fingerprint.canonical} is not an agent certificate"
