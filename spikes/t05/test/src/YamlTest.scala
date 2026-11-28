package com.worxbend.obsctl.spikes.t05

import wvlet.uni.json.JSON
import wvlet.uni.test.*
import wvlet.uni.text.yaml.YAML
import wvlet.uni.weaver.Weaver

final case class Limits(max_sessions: Int) derives Weaver
final case class Relay(password_file: String, limits: Limits) derives Weaver

/** Question (h): editing YAML in place, and decoding errors. */
class YamlTest extends UniTest:
  private val relayYml =
    """# relay configuration
      |password_file: /run/secrets/gateway_password
      |agent:
      |  certificates: [ "sha256:77c1" ]   # the agent
      |clients:
      |  - name: laptop
      |    certificates: [ "sha256:b21e" ]
      |limits:
      |  max_sessions: 16
      |""".stripMargin

  private def show(label: String, yaml: String): Unit =
    info(s"(h) ${label}:\n${yaml}")

  test("(h) set appends to a flow list and keeps comments") {
    val edited = YAML
      .parseDocument(relayYml)
      .set(Seq("clients", 0, "certificates", 1), "sha256:cc01")
      .toYaml
    show("set clients[0].certificates[1]", edited)
    edited shouldBe relayYml.replace(
      """[ "sha256:b21e" ]""",
      """[ "sha256:b21e", "sha256:cc01" ]"""
    )
  }

  test("(h) remove takes an entry out of a flow list and keeps the comment") {
    val edited = YAML
      .parseDocument(relayYml)
      .remove(Seq("agent", "certificates", 0))
      .toYaml
    show("remove agent.certificates[0]", edited)
    edited shouldBe relayYml.replace("""[ "sha256:77c1" ]""", "[ ]")
    YAML.parse(edited) shouldBe YAML.parse(
      relayYml.replace("""[ "sha256:77c1" ]""", "[]")
    )
  }

  test("(h) set adds a new client as a block entry") {
    val client =
      JSON.parse("""{"name":"phone","certificates":["sha256:dd02"]}""")
    val edited =
      YAML.parseDocument(relayYml).set(Seq("clients", 1), client).toYaml
    show("set clients[1]", edited)
    edited shouldContain "# relay configuration"
    edited shouldContain "  certificates: [ \"sha256:77c1\" ]   # the agent"
    YAML.parse(edited) shouldBe JSON.parse(
      """{"password_file":"/run/secrets/gateway_password",
        |"agent":{"certificates":["sha256:77c1"]},
        |"clients":[{"name":"laptop","certificates":["sha256:b21e"]},
        |{"name":"phone","certificates":["sha256:dd02"]}],
        |"limits":{"max_sessions":16}}""".stripMargin
    )
  }

  test("(h) fromYaml ignores an unknown key, also a nested one") {
    val yaml =
      "password_file: p\nlimits:\n  max_sessions: 3\n  max_sesions: 4\nextra: 1\n"
    YAML.fromYaml[Relay](yaml) shouldBe
      Relay(password_file = "p", limits = Limits(max_sessions = 3))
  }

  test("(h) fromYaml names a missing key") {
    val missing = intercept[Exception](
      YAML.fromYaml[Relay]("password_file: p\nlimits: {}\n")
    )
    info(s"(h) missing key: ${missing}")
    missing.getMessage shouldContain "max_sessions"
  }
