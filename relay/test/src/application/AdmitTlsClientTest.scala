package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.relay.RelayConfigFixture.{
  digest,
  fingerprint,
  load,
  AgentText,
  ExampleYaml,
  GatewayText,
  LaptopText,
}
import com.worxbend.obsctl.relay.domain.{CertificateHeaderError, TlsClientRefusal}
import wvlet.uni.test.*

class AdmitTlsClientTest extends UniTest:
  private val admit = AdmitTlsClient(trust = load(yaml = ExampleYaml).trust)

  test("a fingerprint listed under clients is admitted") {
    admit(certificateHeader = Seq(LaptopText)) shouldBe Right(fingerprint(LaptopText))
  }

  test("the agent's, the relay's own and an unregistered fingerprint are not clients") {
    Seq(AgentText, GatewayText, digest(start = "dead")) foreach { text =>
      admit(certificateHeader = Seq(text)) shouldBe
        Left(TlsClientRefusal.NotAClient(fingerprint = fingerprint(text)))
    }
  }

  test("an unreadable header is refused before any fingerprint is looked up") {
    admit(certificateHeader = Seq.empty) shouldBe
      Left(TlsClientRefusal.UnreadableCertificate(error = CertificateHeaderError.Missing))
  }
