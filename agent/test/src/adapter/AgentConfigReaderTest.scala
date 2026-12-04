package com.worxbend.obsctl.agent.adapter

import com.worxbend.obsctl.agent.AgentConfigFixture.{
  fingerprint,
  withConfigFile,
  Environment,
  ExampleYaml,
  GatewayText,
  IdentityPassword,
  ObsPassword,
}
import com.worxbend.obsctl.agent.domain.{AgentConfig, AgentConfigError, GatewayEndpoint}
import com.worxbend.obsctl.kernel.{ConfigError, SecretError}
import java.nio.file.Path
import wvlet.uni.test.*

class AgentConfigReaderTest extends UniTest:
  /** The loaded configuration and the directory its file was in. */
  private def read(
    yaml:        String,
    environment: Map[String, String] = Environment,
  ): (Either[AgentConfigError, AgentConfig], Path) =
    withConfigFile(yaml = yaml) { file =>
      (AgentConfigReader(environment = environment).read(file = file), file.toAbsolutePath.getParent)
    }

  private def errorOf(yaml: String, environment: Map[String, String] = Environment): String =
    read(yaml = yaml, environment = environment)._1.fold(_.message, config => fail(s"expected an error, got $config"))

  private val minimalYaml =
    s"""gateway: { host: 203.0.113.10, certificates: [ "$GatewayText" ] }
       |identity: { file: agent.p12, password_file: agent.p12.pass }
       |obs: { password_env: OBS_WEBSOCKET_PASSWORD }
       |""".stripMargin

  test("the example file of SPEC 4.5 loads") {
    val (loaded, directory) = read(yaml = ExampleYaml)
    val config              = loaded.fold(error => fail(error.message), identity)
    config.gateway shouldBe
      GatewayEndpoint(host = "203.0.113.10", port = 443, certificates = Set(fingerprint(text = GatewayText)))
    config.identity.file shouldBe directory.resolve("agent.p12")
    config.identity.password.reveal shouldBe IdentityPassword
    config.obs.url shouldBe "ws://127.0.0.1:4455"
    config.obs.password.reveal shouldBe ObsPassword
    config.directory shouldBe directory
  }

  test("printing the configuration shows neither password") {
    val printed = read(yaml = ExampleYaml)._1.fold(error => fail(error.message), _.toString)
    printed shouldNotContain IdentityPassword
    printed shouldNotContain ObsPassword
  }

  test("gateway.port and obs.url take their defaults") {
    val config = read(yaml = minimalYaml)._1.fold(error => fail(error.message), identity)
    config.gateway.port shouldBe 443
    config.obs.url shouldBe "ws://127.0.0.1:4455"
  }

  test("an unknown key fails with its name") {
    errorOf(yaml = ExampleYaml + "extra: 1\n") shouldBe "unknown key 'extra'"
    errorOf(yaml = ExampleYaml.replace("  port: 443\n", "  port: 443\n  tls: true\n")) shouldBe
      "unknown key 'gateway.tls'"
  }

  test("a missing required key fails with its name") {
    errorOf(yaml = ExampleYaml.replace("  host: 203.0.113.10\n", "")) shouldBe "missing required key 'gateway.host'"
    errorOf(yaml = ExampleYaml.replace("  file: agent.p12 ", "  # ")) shouldBe "missing required key 'identity.file'"
  }

  test("an unset OBS password variable fails, naming the key and the variable") {
    read(yaml = ExampleYaml, environment = Map.empty)._1 shouldBe Left(
      AgentConfigError.Unloadable(error =
        ConfigError.SecretUnavailable(
          key   = "obs.password_env",
          error = SecretError.EnvironmentVariableMissing(name = "OBS_WEBSOCKET_PASSWORD"),
        )
      )
    )
  }

  test("a blank host, a port out of range, an empty pin set and a non-ws OBS URL each fail, naming the key") {
    errorOf(yaml = ExampleYaml.replace("host: 203.0.113.10", "host: \" \"")) shouldBe
      "'gateway.host' must not be blank"
    errorOf(yaml = ExampleYaml.replace("port: 443", "port: 0")) shouldBe
      "'gateway.port' is 0, but must be between 1 and 65535"
    errorOf(yaml = ExampleYaml.replace("port: 443", "port: 65536")) shouldBe
      "'gateway.port' is 65536, but must be between 1 and 65535"
    errorOf(yaml = ExampleYaml.replace(s"[ \"$GatewayText\" ]", "[]")) shouldBe
      "'gateway.certificates' must list at least one entry"
    Seq("http://127.0.0.1:4455", "127.0.0.1:4455", "ws:///path", "ws://bad host") foreach { url =>
      errorOf(yaml = ExampleYaml.replace("url: ws://127.0.0.1:4455", s"url: \"$url\"")) shouldBe
        s"'obs.url': '$url' is not a ws:// URL with a host"
    }
  }
