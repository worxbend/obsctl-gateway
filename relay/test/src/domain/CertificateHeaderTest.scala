package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.relay.RelayConfigFixture.{fingerprint, AgentText, LaptopText}
import wvlet.uni.test.*

class CertificateHeaderTest extends UniTest:
  test("one canonical value names its fingerprint") {
    CertificateHeader.parse(values = Seq(AgentText)) shouldBe Right(fingerprint(AgentText))
  }

  test("no value is missing") {
    CertificateHeader.parse(values = Seq.empty) shouldBe Left(CertificateHeaderError.Missing)
  }

  test("two values, even equal ones, are refused") {
    CertificateHeader.parse(values = Seq(AgentText, AgentText)) shouldBe Left(CertificateHeaderError.Several(count = 2))
    CertificateHeader.parse(values = Seq(AgentText, LaptopText)) shouldBe
      Left(CertificateHeaderError.Several(count = 2))
  }

  test("the spellings a file accepts, and anything malformed, are not canonical") {
    val paired = "sha256:" + AgentText.drop("sha256:".length).grouped(2).mkString(":")
    Seq(AgentText.toUpperCase, paired, s" $AgentText", "sha256:77c1", "", s"$AgentText, $AgentText") foreach { value =>
      CertificateHeader.parse(values = Seq(value)) shouldBe Left(CertificateHeaderError.NotCanonical)
    }
  }
