package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.{ConfigError, Sensitive}
import com.worxbend.obsctl.protocol.obs.{AuthenticationParameters, Challenge, ObsAuthentication}
import com.worxbend.obsctl.relay.RelayConfigFixture.{
  fingerprint,
  withConfigFile,
  AgentText,
  ExampleYaml,
  GatewayText,
  LaptopText,
  MinimalYaml,
  Password,
}
import com.worxbend.obsctl.relay.domain.{
  CallerRole,
  CertificateHolder,
  ListenConfig,
  LockoutPolicy,
  PlainListener,
  RelayConfig,
  RelayConfigError,
  RelayLimits,
}
import java.security.SecureRandom
import java.time.Duration
import wvlet.uni.test.*

class RelayConfigReaderTest extends UniTest:
  private val reader = RelayConfigReader(environment = Map.empty, random = SecureRandom())

  private def read(yaml: String, password: String = Password): Either[RelayConfigError, RelayConfig] =
    withConfigFile(yaml = yaml, password = password)(file => reader.read(file = file))

  private val specDefaults = RelayLimits(
    maxSessions          = 16,
    maxPendingHandshakes = 32,
    maxMessageBytes      = 4194304,
    identifyTimeout      = Duration.ofMillis(5000),
    sessionOpenTimeout   = Duration.ofMillis(2000),
    pingInterval         = Duration.ofMillis(5000),
    writeTimeout         = Duration.ofMillis(5000),
    shutdownTimeout      = Duration.ofMillis(5000),
  )

  test("the example file of SPEC 4.5 loads with every value it states") {
    read(yaml = ExampleYaml) shouldMatch {
      case Right(config) =>
        config.listen shouldBe ListenConfig(
          host    = "127.0.0.1",
          plain   = PlainListener(port = 8455, isEnabled = true),
          tlsPort = 8443,
        )
        config.trust.gatewayCertificates shouldBe Seq(fingerprint(GatewayText))
        config.trust.agentCertificates shouldBe Seq(fingerprint(AgentText))
        config.trust.clients.map(client => client.name -> client.certificates) shouldBe
          Seq("laptop" -> Seq(fingerprint(LaptopText)))
        config.allowedAddresses shouldBe Seq.empty
        config.limits shouldBe specDefaults
        config.lockout shouldBe LockoutPolicy(
          failures = 5,
          window   = Duration.ofSeconds(60),
          duration = Duration.ofSeconds(60),
        )
    }
  }

  test("every key but the password file and the certificate lists takes the default of SPEC 4.5") {
    read(yaml = MinimalYaml) shouldMatch {
      case Right(config) =>
        config.listen shouldBe ListenConfig(
          host    = "127.0.0.1",
          plain   = PlainListener(port = 8455, isEnabled = true),
          tlsPort = 8443,
        )
        config.allowedAddresses shouldBe Seq.empty
        config.limits shouldBe specDefaults
        config.lockout shouldBe LockoutPolicy(
          failures = 5,
          window   = Duration.ofSeconds(60),
          duration = Duration.ofSeconds(60),
        )
    }
  }

  test("a section given in part keeps the defaults of the keys it leaves out") {
    read(yaml = MinimalYaml + "listen: { plain: { enabled: false } }\nlimits: { max_sessions: 4 }\n") shouldMatch {
      case Right(config) =>
        config.listen.plain shouldBe PlainListener(port = 8455, isEnabled = false)
        config.limits shouldBe specDefaults.copy(maxSessions = 4)
    }
  }

  test("the password file is kept only as a verifier that accepts the password") {
    read(yaml = ExampleYaml) shouldMatch {
      case Right(config) =>
        val challenge = Challenge.random(random = SecureRandom())
        val response  = ObsAuthentication.respond(
          password   = Sensitive(Password),
          parameters = AuthenticationParameters(challenge = challenge, salt = config.password.salt),
        )
        config.password.matches(authentication = Some(response), challenge = challenge) shouldBe true
        config.password.matches(authentication = Some(response.reverse), challenge = challenge) shouldBe false
    }
  }

  test("a fingerprint under both the relay itself and a client fails") {
    read(yaml = ExampleYaml.replace(s"[ \"$LaptopText\" ]", s"[ \"$GatewayText\" ]")) shouldBe Left(
      RelayConfigError.FingerprintWithSeveralRoles(
        fingerprint = fingerprint(GatewayText),
        holders     = Seq(CertificateHolder.Gateway, CertificateHolder.Client(name = "laptop")),
      )
    )
  }

  test("a fingerprint under two clients fails") {
    val twoClients = ExampleYaml.replace(
      "clients:\n",
      s"clients:\n  - name: phone\n    certificates: [ \"$LaptopText\" ]\n",
    )
    read(yaml = twoClients) shouldBe Left(
      RelayConfigError.FingerprintWithSeveralRoles(
        fingerprint = fingerprint(LaptopText),
        holders     = Seq(CertificateHolder.Client(name = "phone"), CertificateHolder.Client(name = "laptop")),
      )
    )
  }

  test("a fingerprint written twice for the same holder, in two spellings, is one role") {
    val twice = ExampleYaml.replace(s"[ \"$AgentText\" ]", s"[ \"$AgentText\", \"${AgentText.toUpperCase}\" ]")
    read(yaml = twice).map(_.trust.agentCertificates) shouldBe Right(Seq(fingerprint(AgentText)))
  }

  test("two clients with the same name fail, naming it") {
    val twoLaptops = ExampleYaml.replace("clients:\n", "clients:\n  - { name: laptop, certificates: [] }\n")
    read(yaml = twoLaptops) shouldBe Left(RelayConfigError.DuplicateClientName(name = "laptop"))
  }

  test("allowed_addresses holds IPv4 and IPv6 blocks") {
    read(yaml = ExampleYaml.replace("allowed_addresses: []", "allowed_addresses: [ 192.0.2.0/24, \"2001:db8::/32\" ]"))
      .map(_.allowedAddresses.map(_.text)) shouldBe Right(Seq("192.0.2.0/24", "2001:db8:0:0:0:0:0:0/32"))
  }

  test("an address block that is not one fails with the path of its key") {
    Seq("192.0.2.0", "192.0.2.0/33", "2001:db8::/129", "example.com/24", "192.0.2.0/-1", "") foreach { text =>
      read(yaml =
        ExampleYaml.replace("allowed_addresses: []", s"allowed_addresses: [ 10.0.0.0/8, \"$text\" ]")
      ) shouldBe
        Left(RelayConfigError.InvalidAddressBlock(key = "allowed_addresses[1]", text = text))
    }
  }

  test("a limit of zero fails, naming its key") {
    val result = read(yaml = ExampleYaml.replace("max_pending_handshakes: 32", "max_pending_handshakes: 0"))
    result shouldBe
      Left(RelayConfigError.OutOfRange(key = "limits.max_pending_handshakes", value = 0, range = "at least 1"))
    result.left.map(_.message) shouldMatch { case Left(message) =>
      message shouldContain "'limits.max_pending_handshakes'"
    }
  }

  test("a negative lockout window fails, naming its key") {
    read(yaml = ExampleYaml.replace("window_s: 60", "window_s: -1")) shouldBe
      Left(RelayConfigError.OutOfRange(key = "lockout.window_s", value = -1, range = "at least 1"))
  }

  test("a port above 65535 fails, naming its key") {
    read(yaml = ExampleYaml.replace("port: 8443", "port: 65536")) shouldBe
      Left(RelayConfigError.OutOfRange(key = "listen.tls.port", value = 65536, range = "between 0 and 65535"))
  }

  test("port 0, which asks for a free port, loads") {
    read(yaml = ExampleYaml.replace("port: 8455", "port: 0")).map(_.listen.plain.port) shouldBe Right(0)
  }

  test("each read makes a new salt") {
    val salts = (1 to 2).map(_ => read(yaml = ExampleYaml).map(_.password.salt.text))
    salts.distinct.size shouldBe 2
  }

  test("the snapshot answers client, agent or none for a fingerprint") {
    read(yaml = ExampleYaml) shouldMatch {
      case Right(config) =>
        config.trust.roleOf(fingerprint(AgentText)) shouldBe Some(CallerRole.Agent)
        config.trust.roleOf(fingerprint(LaptopText)) shouldBe Some(CallerRole.Client(name = "laptop"))
        config.trust.roleOf(fingerprint(GatewayText)) shouldBe None
    }
  }

  test("a fingerprint under both agent and clients fails, naming it and both roles") {
    val result = read(yaml = ExampleYaml.replace(s"[ \"$LaptopText\" ]", s"[ \"$AgentText\" ]"))
    result shouldBe Left(
      RelayConfigError.FingerprintWithSeveralRoles(
        fingerprint = fingerprint(AgentText),
        holders     = Seq(CertificateHolder.Agent, CertificateHolder.Client(name = "laptop")),
      )
    )
    result.left.map(_.message) shouldMatch {
      case Left(message) =>
        message shouldContain AgentText
        message shouldContain "the agent"
        message shouldContain "client 'laptop'"
    }
  }

  test("a password under 16 characters fails, naming the rule and not the password") {
    val short = "fifteen-chars!!"
    short.length shouldBe 15
    val result = read(yaml = ExampleYaml, password = short)
    result shouldBe Left(RelayConfigError.PasswordTooShort(minimumLength = 16))
    result.left.map(_.message) shouldMatch {
      case Left(message) =>
        message shouldContain "16 characters"
        message shouldNotContain short
    }
  }

  test("a password of exactly 16 characters loads") {
    read(yaml = ExampleYaml, password = "sixteen-chars!!!").isRight shouldBe true
  }

  test("an unknown key fails, naming it") {
    read(yaml = ExampleYaml.replace("  max_sessions: 16", "  max_session: 16")) shouldBe
      Left(RelayConfigError.Unloadable(error = ConfigError.UnknownKey(key = "limits.max_session")))
  }

  test("a missing certificate list fails, naming it") {
    read(yaml = MinimalYaml.replace("agent: { certificates: [ \"" + AgentText + "\" ] }\n", "")) shouldBe
      Left(RelayConfigError.Unloadable(error = ConfigError.MissingKey(key = "agent")))
  }

  test("a missing password file fails, naming its key") {
    read(yaml = ExampleYaml.replace("password_file: gateway_password", "password_file: absent")) shouldMatch {
      case Left(RelayConfigError.Unloadable(ConfigError.SecretUnavailable("password_file", _))) =>
    }
  }

  test("a malformed fingerprint fails with the path of its key") {
    read(yaml = ExampleYaml.replace(LaptopText, "sha256:b21e")) shouldMatch {
      case Left(RelayConfigError.Unloadable(ConfigError.InvalidFingerprint("clients[0].certificates[0]", _))) =>
    }
  }

  test("a blank listen.host fails, naming its key") {
    Seq("\"\"", "\"  \"") foreach { host =>
      read(yaml = ExampleYaml.replace("host: 127.0.0.1", s"host: $host")) shouldBe
        Left(RelayConfigError.BlankValue(key = "listen.host"))
    }
  }

  test("an address block with bits set past its prefix fails with the path of its key") {
    Seq("192.0.2.1/24", "11.0.0.0/7", "2001:db8::1/32") foreach { text =>
      read(yaml = ExampleYaml.replace("allowed_addresses: []", s"allowed_addresses: [ \"$text\" ]")) shouldBe
        Left(RelayConfigError.InvalidAddressBlock(key = "allowed_addresses[0]", text = text))
    }
  }

  test("an address block whose prefix covers the whole address loads") {
    read(yaml = ExampleYaml.replace("allowed_addresses: []", "allowed_addresses: [ 192.0.2.7/32, 0.0.0.0/0 ]"))
      .map(_.allowedAddresses.map(_.text)) shouldBe Right(Seq("192.0.2.7/32", "0.0.0.0/0"))
  }
