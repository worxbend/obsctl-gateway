package com.worxbend.obsctl.spikes.t03

import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.HexFormat

/** SHA-256 over the DER certificate, as `sha256:` plus 64 lower-case hex digits
  * (SPEC 4.4).
  */
opaque type Fingerprint = String

object Fingerprint:
  def of(certificate: X509Certificate): Fingerprint =
    val digest =
      MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded)
    s"sha256:${HexFormat.of().formatHex(digest)}"

  extension (fingerprint: Fingerprint) def canonical: String = fingerprint
