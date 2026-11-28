package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.kernel.CertificateFingerprint

/** Why the edge's certificate header does not name one caller. */
enum CertificateHeaderError:
  case Missing
  case Several(count: Int)
  case NotCanonical

  def message: String = this match
    case Missing        => "no certificate header"
    case Several(count) => s"$count certificate headers"
    case NotCanonical   => "the certificate header is not a canonical fingerprint"

/** `X-Obsctl-Client-Cert` on the TLS-side listener (SPEC 4.4): the edge always writes exactly one canonical value, so
  * anything else did not come from the edge and names no one. The looser spellings files accept are refused here.
  */
object CertificateHeader:
  def parse(values: Seq[String]): Either[CertificateHeaderError, CertificateFingerprint] = values match
    case Seq()      => Left(CertificateHeaderError.Missing)
    case Seq(value) =>
      CertificateFingerprint
        .parse(text = value)
        .toOption
        .filter(_.canonical == value)
        .toRight(CertificateHeaderError.NotCanonical)
    case several => Left(CertificateHeaderError.Several(count = several.size))
