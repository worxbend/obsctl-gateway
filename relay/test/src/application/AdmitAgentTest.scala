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
import com.worxbend.obsctl.relay.domain.{AgentRefusal, CertificateHeaderError}
import wvlet.uni.test.*

class AdmitAgentTest extends UniTest:
  private val admit = AdmitAgent(trust = load(yaml = ExampleYaml).trust)

  test("the agent's fingerprint is admitted") {
    admit(certificateHeader = Seq(AgentText)) shouldBe Right(fingerprint(AgentText))
  }

  test("a client's, the relay's own and an unregistered fingerprint are not the agent") {
    Seq(LaptopText, GatewayText, digest(start = "dead")) foreach { text =>
      admit(certificateHeader = Seq(text)) shouldBe Left(AgentRefusal.NotTheAgent(fingerprint = fingerprint(text)))
    }
  }

  test("an unreadable header is refused before any fingerprint is looked up") {
    admit(certificateHeader = Seq.empty) shouldBe
      Left(AgentRefusal.UnreadableCertificate(error = CertificateHeaderError.Missing))
  }
