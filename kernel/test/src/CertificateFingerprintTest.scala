package com.worxbend.obsctl.kernel

import wvlet.uni.test.*
import wvlet.uni.weaver.Weaver

class CertificateFingerprintTest extends UniTest:
  private val digest    = "3f9a00112233445566778899aabbccddeeff00112233445566778899aabbccdd"
  private val canonical = s"sha256:$digest"
  private val pairs     = digest.grouped(2).mkString(":")

  private def parsedText(text: String): Either[FingerprintError, String] =
    CertificateFingerprint.parse(text).map(_.canonical)

  test("the canonical text parses to itself") {
    parsedText(canonical) shouldBe Right(canonical)
  }

  test("upper case parses to the canonical text") {
    parsedText(canonical.toUpperCase) shouldBe Right(canonical)
  }

  test("colon separators parse to the canonical text") {
    parsedText(s"sha256:$pairs") shouldBe Right(canonical)
  }

  test("upper case with colon separators parses to the canonical text") {
    parsedText(s"SHA256:${pairs.toUpperCase}") shouldBe Right(canonical)
  }

  test("toString prints the canonical text") {
    CertificateFingerprint.parse(s"SHA256:${pairs.toUpperCase}").map(_.toString) shouldBe Right(canonical)
  }

  test("equal fingerprints compare equal") {
    CertificateFingerprint.parse(canonical) shouldBe CertificateFingerprint.parse(s"sha256:$pairs")
  }

  test("a digest without the sha256: prefix is an error") {
    parsedText(digest) shouldBe Left(FingerprintError.MissingPrefix)
  }

  test("another algorithm prefix is an error") {
    parsedText(s"sha1:$digest") shouldBe Left(FingerprintError.MissingPrefix)
  }

  test("the empty text is an error") {
    parsedText("") shouldBe Left(FingerprintError.MissingPrefix)
  }

  test("63 or 65 hex digits are an error") {
    parsedText(canonical.dropRight(1)) shouldBe Left(FingerprintError.MalformedDigest)
    parsedText(s"${canonical}0") shouldBe Left(FingerprintError.MalformedDigest)
  }

  test("a non-hex digit is an error") {
    parsedText(s"sha256:g${digest.drop(1)}") shouldBe Left(FingerprintError.MalformedDigest)
  }

  test("separators on only some pairs are an error") {
    parsedText(s"sha256:${digest.take(2)}:${digest.drop(2)}") shouldBe Left(FingerprintError.MalformedDigest)
  }

  test("a trailing separator is an error") {
    parsedText(s"sha256:$pairs:") shouldBe Left(FingerprintError.MalformedDigest)
  }

  test("surrounding whitespace is an error") {
    parsedText(s" $canonical") shouldBe Left(FingerprintError.MissingPrefix)
    parsedText(s"$canonical ") shouldBe Left(FingerprintError.MalformedDigest)
  }

  test("the error message names the expected form") {
    FingerprintError.MalformedDigest.message shouldContain "64 hex digits"
    FingerprintError.MissingPrefix.message shouldContain "sha256:"
  }

  test("the Weaver writes the canonical text and reads any accepted form") {
    val weaver = summon[Weaver[CertificateFingerprint]]
    CertificateFingerprint.parse(s"sha256:$pairs").map(fingerprint => weaver.toJson(fingerprint)) shouldBe
      Right(s"\"$canonical\"")
    weaver.fromJson(s"\"SHA256:${pairs.toUpperCase}\"").canonical shouldBe canonical
  }

  test("the Weaver refuses a malformed fingerprint with its message") {
    intercept[IllegalArgumentException] {
      summon[Weaver[CertificateFingerprint]].fromJson("\"sha256:b21e\"")
    }.getMessage shouldContain "64 hex digits"
  }
