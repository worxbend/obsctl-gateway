package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.kernel.CertificateFingerprint

/** Where an admitted client socket came in. A reload closes one door, or one certificate, and leaves the rest. */
enum ClientOrigin:
  case Plain
  case Tls(fingerprint: CertificateFingerprint)
