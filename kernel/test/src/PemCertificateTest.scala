package com.worxbend.obsctl.kernel

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import wvlet.uni.test.*

class PemCertificateTest extends UniTest:
  private val certificate = TestCertificates.file("relay.crt")

  test("the fingerprint equals openssl sha256 after normalisation") {
    val printed = openssl("-fingerprint", "-sha256")
    val digest  = printed.split("=", 2)(1).trim
    val parsed  = CertificateFingerprint.parse(s"sha256:$digest")

    PemCertificate.read(file = certificate).map(_.fingerprint) shouldBe parsed
  }

  test("the expiry date equals openssl notAfter") {
    val printed = openssl("-enddate").stripPrefix("notAfter=").replaceAll(" +", " ")
    val expires = ZonedDateTime
      .parse(printed, DateTimeFormatter.ofPattern("MMM d HH:mm:ss yyyy z", Locale.US))
      .toInstant

    PemCertificate.read(file = certificate).map(_.expiresAt) shouldBe Right(expires)
  }

  test("a file that is not a certificate is a typed error") {
    val file = Files.createTempFile("obsctl-not-a-cert", ".pem")
    try
      Files.writeString(file, "not a certificate")
      PemCertificate.read(file = file) shouldBe Left(CertificateReadError.NotACertificate(file = file))
    finally
      val _ = Files.deleteIfExists(file)
  }

  private def openssl(flag: String, extra: String*): String =
    val command = Seq("openssl", "x509", "-in", certificate.toString, "-noout", flag) ++ extra
    val process = ProcessBuilder(command*).redirectErrorStream(true).start()
    val output  = String(process.getInputStream.readAllBytes(), UTF_8).trim
    val exit    = process.waitFor()
    if exit != 0 then throw IllegalStateException(s"openssl exited $exit")
    output
