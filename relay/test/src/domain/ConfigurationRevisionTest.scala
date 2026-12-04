package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.relay.RelayConfigFixture.{digest, fingerprint, load, LaptopText, LoopbackYaml}
import wvlet.uni.test.*

class ConfigurationRevisionTest extends UniTest:
  test("restart-only keys stay, and a removed client certificate is named") {
    val previous = load(yaml = LoopbackYaml)
    val proposed = load(yaml = edited)
    val revision = ConfigurationRevision.between(
      previous = previous,
      proposed = proposed,
      password = previous.password,
    )

    revision.restartKeys shouldBe Seq(
      "listen.host",
      "listen.plain.port",
      "listen.tls.port",
      "limits.max_message_bytes",
      "limits.ping_interval_ms",
      "limits.write_timeout_ms",
    )
    revision.applied.listen.host shouldBe "127.0.0.1"
    revision.applied.listen.plain.port shouldBe previous.listen.plain.port
    revision.applied.listen.plain.isEnabled shouldBe false
    revision.applied.listen.tlsPort shouldBe previous.listen.tlsPort
    revision.applied.limits.maxMessageBytes shouldBe previous.limits.maxMessageBytes
    revision.applied.limits.pingInterval shouldBe previous.limits.pingInterval
    revision.applied.limits.writeTimeout shouldBe previous.limits.writeTimeout
    revision.applied.limits.maxSessions shouldBe 4
    revision.applied.password shouldBe previous.password
    revision.removedClientFingerprints shouldBe Set(fingerprint(LaptopText))
    revision.removedAgentFingerprints shouldBe empty
    revision.plainDoorStopped shouldBe true
    revision.plainDoorStarted shouldBe false
    revision.gatewayCertificatesChanged shouldBe true
  }

  test("an unchanged file asks for nothing, and a switched-on plain door is started") {
    val disabled = load(yaml = LoopbackYaml.replace("enabled: true", "enabled: false"))
    val enabled  = load(yaml = LoopbackYaml)
    val revision = ConfigurationRevision.between(
      previous = disabled,
      proposed = enabled,
      password = enabled.password,
    )

    revision.restartKeys shouldBe empty
    revision.removedClientFingerprints shouldBe empty
    revision.removedAgentFingerprints shouldBe empty
    revision.plainDoorStopped shouldBe false
    revision.plainDoorStarted shouldBe true
    revision.gatewayCertificatesChanged shouldBe false
    revision.applied.password shouldBe enabled.password
    revision.applied.listen.plain.isEnabled shouldBe true
  }

  private val edited: String =
    LoopbackYaml
      .replace("host: 127.0.0.1", "host: localhost")
      .replace("plain: { port: 0, enabled: true }", "plain: { port: 1, enabled: false }")
      .replace("tls:   { port: 0 }", "tls:   { port: 2 }")
      .replace("max_message_bytes: 4194304", "max_message_bytes: 8192")
      .replace("ping_interval_ms: 5000", "ping_interval_ms: 6000")
      .replace("write_timeout_ms: 5000", "write_timeout_ms: 7000")
      .replace("max_sessions: 16", "max_sessions: 4")
      .replace(s"""    certificates: [ "$LaptopText" ]""", "    certificates: [ ]")
      .replace(s"  - ${digest(start = "3f9a")}", s"  - ${digest(start = "3f9a")}\n  - ${digest(start = "aa11")}")
