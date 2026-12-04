package com.worxbend.obsctl.agent.domain

import com.worxbend.obsctl.agent.TestCertificates
import com.worxbend.obsctl.agent.adapter.IdentityCertificate
import com.worxbend.obsctl.kernel.{CertificateFingerprint, Sensitive}
import java.time.{Duration, Instant}
import wvlet.uni.test.*

class ExpiryWarningTest extends UniTest:
  private val expiresAt   = Instant.parse("2030-01-31T00:00:00Z")
  private val fingerprint =
    CertificateFingerprint.parse(text = "sha256:" + "ab" * 32).fold(error => fail(error.message), identity)

  test("warns from 30 days before expiry, including the boundary and a certificate that has already expired") {
    val boundary = expiresAt.minus(Duration.ofDays(30))
    warning(now = boundary.minusNanos(1)) shouldBe None
    val atBoundary = warning(now = boundary)
    atBoundary.isDefined shouldBe true
    atBoundary.foreach { message =>
      message shouldContain fingerprint.canonical
      message shouldContain "expires at"
      message shouldNotContain "spike"
    }
    warning(now = expiresAt.plus(Duration.ofDays(1))).isDefined shouldBe true
  }

  test("the agent identity certificate can be read for the expiry warning") {
    val certificate = IdentityCertificate.read(file = TestCertificates.file("agent.p12"), password = Sensitive("spike"))
    val read        = certificate.getOrElse(fail("the identity certificate was not read"))
    val expires     = read.getNotAfter.toInstant
    val message     = ExpiryWarning.warning(
      kind        = CertificateKind.Identity,
      fingerprint = CertificateFingerprint.of(read),
      expiresAt   = expires,
      now         = expires.minus(Duration.ofDays(30)),
    )
    message.isDefined shouldBe true
    message.foreach(_ shouldNotContain "spike")
  }

  private def warning(now: Instant): Option[String] =
    ExpiryWarning.warning(
      kind        = CertificateKind.Relay,
      fingerprint = fingerprint,
      expiresAt   = expiresAt,
      now         = now,
    )
