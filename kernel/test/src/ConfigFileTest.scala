package com.worxbend.obsctl.kernel

import com.worxbend.obsctl.kernel.ConfigFile.given
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.util.Comparator
import wvlet.uni.test.*
import wvlet.uni.weaver.Weaver

final case class TestListen(host: String, port: Int, enabled: Option[Boolean]) derives Weaver
final case class TestIdentity(file: Path, password_file: Sensitive[String]) derives Weaver
final case class TestObs(url: String, password_env: Sensitive[String]) derives Weaver
final case class TestClient(name: String, certificates: Seq[String]) derives Weaver
final case class TestConfig(listen: TestListen, identity: TestIdentity, obs: TestObs, clients: Seq[TestClient])
    derives Weaver
final case class MisnamedSecret(password: Sensitive[String]) derives Weaver
final case class WithDefault(port: Int, enabled: Boolean = true) derives Weaver
final case class WithFingerprints(certificates: Seq[CertificateFingerprint]) derives Weaver
final case class PinnedClient(name: String, certificates: Seq[CertificateFingerprint]) derives Weaver
final case class PinnedClients(clients: Seq[PinnedClient]) derives Weaver
final case class GatewayPasswordFile(password_file: Sensitive[String]) derives Weaver

class ConfigFileTest extends UniTest:
  private val identityPassword = "p12-password-value"
  private val obsPassword      = "obs-password-value"
  private val environment      = Map("OBS_PW" -> obsPassword)

  private val validYaml =
    """listen:
      |  host: 127.0.0.1
      |  port: 8455
      |identity:
      |  file: keys/agent.p12              # relative to this file
      |  password_file: agent.p12.pass
      |obs:
      |  url: ws://127.0.0.1:4455
      |  password_env: OBS_PW
      |clients:
      |  - name: laptop
      |    certificates: [ "sha256:b21e" ]
      |  - name: phone
      |    certificates: []
      |""".stripMargin

  private def withDirectory[A](body: Path => A): A =
    val directory = Files.createTempDirectory("kernel-config")
    try body(directory)
    finally Files.walk(directory).sorted(Comparator.reverseOrder()).forEach(path => Files.delete(path))

  private def loadYaml(directory: Path, yaml: String): Either[ConfigError, TestConfig] =
    val configFile = Files.writeString(directory.resolve("config.yml"), yaml)
    ConfigFile.load[TestConfig](file = configFile, environment = environment)

  // Not inline, so `Surface.of` inside `load` sees only the type parameter, not the case class behind it.
  private def loadThroughGenericMethod[A](file: Path)(using Weaver[A]): Either[ConfigError, A] =
    ConfigFile.load[A](file = file, environment = environment)

  private def withSecretFile[A](body: Path => A): A =
    withDirectory { directory =>
      writeOwnerOnly(directory = directory, name = "agent.p12.pass", text = s"$identityPassword\n")
      body(directory)
    }

  private def loadWithSecret(yaml: String): Either[ConfigError, TestConfig] =
    withSecretFile(directory => loadYaml(directory = directory, yaml = yaml))

  test("a valid file loads into the configuration type") {
    loadWithSecret(validYaml) shouldMatch {
      case Right(config) =>
        config.listen shouldBe TestListen(host = "127.0.0.1", port = 8455, enabled = None)
        config.obs.url shouldBe "ws://127.0.0.1:4455"
        config.clients shouldBe Seq(
          TestClient(name = "laptop", certificates = Seq("sha256:b21e")),
          TestClient(name = "phone", certificates  = Seq.empty),
        )
    }
  }

  test("a relative path resolves against the directory of the file") {
    withSecretFile { directory =>
      loadYaml(directory = directory, yaml = validYaml).map(_.identity.file) shouldBe
        Right(directory.resolve("keys/agent.p12").toAbsolutePath.normalize())
    }
  }

  test("an absolute path stays as written") {
    loadWithSecret(validYaml.replace("keys/agent.p12", "/etc/obsctl/agent.p12")).map(_.identity.file) shouldBe
      Right(Path.of("/etc/obsctl/agent.p12"))
  }

  test("a *_file reference becomes the file's content, without one trailing newline") {
    loadWithSecret(validYaml).map(_.identity.password_file.reveal) shouldBe Right(identityPassword)
  }

  test("only one trailing newline is stripped from a secret file") {
    withDirectory { directory =>
      writeOwnerOnly(directory = directory, name = "agent.p12.pass", text = s"$identityPassword\n\n")
      loadYaml(directory = directory, yaml = validYaml).map(_.identity.password_file.reveal) shouldBe
        Right(s"$identityPassword\n")
    }
  }

  test("a trailing CRLF counts as one newline") {
    withDirectory { directory =>
      writeOwnerOnly(directory = directory, name = "agent.p12.pass", text = s"$identityPassword\r\n")
      loadYaml(directory = directory, yaml = validYaml).map(_.identity.password_file.reveal) shouldBe
        Right(identityPassword)
    }
  }

  test("a Sensitive field under a key without _file or _env is a defect in the configuration type") {
    withDirectory { directory =>
      val configFile = Files.writeString(directory.resolve("config.yml"), "password: x\n")
      intercept[IllegalArgumentException] {
        ConfigFile.load[MisnamedSecret](file = configFile, environment = environment)
      }.getMessage shouldContain "'password'"
    }
  }

  test("a *_env reference becomes the variable's value") {
    loadWithSecret(validYaml).map(_.obs.password_env.reveal) shouldBe Right(obsPassword)
  }

  test("the loaded configuration does not print its secrets") {
    loadWithSecret(validYaml).map(_.toString) shouldMatch {
      case Right(text) =>
        text shouldNotContain identityPassword
        text shouldNotContain obsPassword
    }
  }

  test("an unknown top-level key fails with a message naming it") {
    val result = loadWithSecret(validYaml + "extra: 1\n")
    result shouldBe Left(ConfigError.UnknownKey(key = "extra"))
    result.left.map(_.message) shouldMatch { case Left(message) => message shouldContain "'extra'" }
  }

  test("an unknown nested key fails with its path") {
    loadWithSecret(validYaml.replace("  port: 8455", "  port: 8455\n  prot: 1")) shouldBe
      Left(ConfigError.UnknownKey(key = "listen.prot"))
  }

  test("an unknown key in a list entry fails with its index") {
    loadWithSecret(validYaml.replace("  - name: phone", "  - name: phone\n    nmae: x")) shouldBe
      Left(ConfigError.UnknownKey(key = "clients[1].nmae"))
  }

  test("a missing required key fails with a message naming it") {
    val result = loadWithSecret(validYaml.replace("  port: 8455\n", ""))
    result shouldBe Left(ConfigError.MissingKey(key = "listen.port"))
    result.left.map(_.message) shouldMatch { case Left(message) => message shouldContain "'listen.port'" }
  }

  test("a missing optional key is allowed") {
    loadWithSecret(validYaml.replace("  port: 8455", "  port: 8455\n  enabled: false"))
      .map(_.listen.enabled) shouldBe Right(Some(false))
  }

  test("a missing secret file is a typed error naming the key and the file") {
    withDirectory { directory =>
      val file   = directory.resolve("agent.p12.pass").toAbsolutePath.normalize()
      val result = loadYaml(directory = directory, yaml = validYaml)
      result shouldBe Left(
        ConfigError.SecretUnavailable(key = "identity.password_file", error = SecretError.FileMissing(file = file))
      )
      result.left.foreach { error =>
        error.message shouldContain "does not exist"
        error.message shouldNotContain "group or other"
        error.message shouldNotContain identityPassword
      }
    }
  }

  test("a gateway password file at 0600 loads") {
    gatewayPassword(mode = "rw-------").loaded.map(_.reveal) shouldBe Right(identityPassword)
  }

  test("a gateway password file at 0400 loads") {
    gatewayPassword(mode = "r--------").loaded.map(_.reveal) shouldBe Right(identityPassword)
  }

  test("a gateway password file at 0700 loads") {
    gatewayPassword(mode = "rwx------").loaded.map(_.reveal) shouldBe Right(identityPassword)
  }

  test("a gateway password file at 0644 is refused and the message names the path, not the password") {
    refuseGatewayPassword(mode = "rw-r--r--")
  }

  test("a gateway password file at 0640 is refused and the message names the path, not the password") {
    refuseGatewayPassword(mode = "rw-r-----")
  }

  test("a gateway password file at 0666 is refused and the message names the path, not the password") {
    refuseGatewayPassword(mode = "rw-rw-rw-")
  }

  test("an identity password file at 0600 loads") {
    identityPasswordFile(mode = "rw-------").loaded.map(_.reveal) shouldBe Right(identityPassword)
  }

  test("an identity password file at 0644 is refused and the message names the path, not the password") {
    val load = identityPasswordFile(mode = "rw-r--r--")
    refuseSecret(key = "identity.password_file", load = load)
  }

  test("a secret file without a POSIX view fails closed and the message names the path, not the secret") {
    val file  = Path.of("gateway_password")
    val error = OwnerOnlyFile.secret(file = file)(_ => throw UnsupportedOperationException(identityPassword))
    error shouldBe Left(SecretError.GroupOrOther(file = file))
    error.left.foreach { failure =>
      failure.message shouldContain file.toString
      failure.message shouldNotContain identityPassword
      failure.message shouldNotContain "UnsupportedOperationException"
    }
  }

  test("a secret file with group or other execute is refused") {
    val file        = Path.of("gateway_password")
    val permissions = PosixFilePermissions.fromString("rwx--x--x")
    val error       = OwnerOnlyFile.secret(file = file)(_ => permissions)
    error shouldBe Left(SecretError.GroupOrOther(file = file))
    error.left.foreach(_.message shouldNotContain identityPassword)
  }

  test("a missing environment variable is a typed error naming the key and the variable") {
    loadWithSecret(validYaml.replace("OBS_PW", "OBS_UNSET")) shouldBe Left(
      ConfigError.SecretUnavailable(
        key   = "obs.password_env",
        error = SecretError.EnvironmentVariableMissing(name = "OBS_UNSET"),
      )
    )
  }

  test("a value of the wrong type fails with its path") {
    loadWithSecret(validYaml.replace("port: 8455", "port: abc")) shouldBe
      Left(ConfigError.WrongType(key = "listen.port", expected = "an integer"))
  }

  test("an integer out of range fails with its path") {
    loadWithSecret(validYaml.replace("port: 8455", "port: 99999999999")) shouldBe
      Left(ConfigError.WrongType(key = "listen.port", expected = "an integer"))
  }

  test("a number where text is expected fails with its path") {
    loadWithSecret(validYaml.replace("name: laptop", "name: 12")) shouldBe
      Left(ConfigError.WrongType(key = "clients[0].name", expected = "a string"))
  }

  test("a scalar where a mapping is expected fails with its path") {
    loadWithSecret(validYaml.replace("listen:\n  host: 127.0.0.1\n  port: 8455\n", "listen: 5\n")) shouldBe
      Left(ConfigError.WrongType(key = "listen", expected = "a mapping"))
  }

  test("an empty required value fails with its path") {
    loadWithSecret(validYaml.replace("host: 127.0.0.1", "host:")) shouldBe
      Left(ConfigError.WrongType(key = "listen.host", expected = "a string"))
  }

  test("an empty file fails as not a mapping") {
    withDirectory(directory => loadYaml(directory = directory, yaml = "")) shouldMatch {
      case Left(error @ ConfigError.WrongType("", "a mapping")) => error.message shouldContain "the document"
    }
  }

  test("malformed YAML fails with the parser's reason") {
    withDirectory(directory => loadYaml(directory = directory, yaml = "listen: {\n")) shouldMatch {
      case Left(ConfigError.MalformedYaml(_, reason)) => reason shouldContain "line"
    }
  }

  test("a file with two YAML documents fails as malformed") {
    withDirectory(directory => loadYaml(directory = directory, yaml = validYaml + "---\n" + validYaml)) shouldMatch {
      case Left(ConfigError.MalformedYaml(_, reason)) => reason shouldContain "single YAML document"
    }
  }

  test("a missing field with a default value takes the default") {
    withDirectory { directory =>
      val configFile = Files.writeString(directory.resolve("config.yml"), "port: 1\n")
      ConfigFile.load[WithDefault](file = configFile, environment = environment) shouldBe
        Right(WithDefault(port = 1, enabled = true))
    }
  }

  test("a present field with a default value is still checked") {
    withDirectory { directory =>
      val configFile = Files.writeString(directory.resolve("config.yml"), "port: 1\nenabled: yes-please\n")
      ConfigFile.load[WithDefault](file = configFile, environment = environment) shouldBe
        Left(ConfigError.WrongType(key = "enabled", expected = "true or false"))
    }
  }

  test("a fingerprint field parses to the canonical text") {
    withDirectory { directory =>
      val digest     = "ab" * 32
      val configFile =
        Files.writeString(directory.resolve("config.yml"), s"certificates: [ \"SHA256:${digest.toUpperCase}\" ]\n")
      ConfigFile.load[WithFingerprints](
        file        = configFile,
        environment = environment,
      ).map(_.certificates.map(_.canonical)) shouldBe
        Right(Seq(s"sha256:$digest"))
    }
  }

  test("a malformed fingerprint field fails with the fingerprint error and its key") {
    withDirectory { directory =>
      val configFile = Files.writeString(directory.resolve("config.yml"), "certificates: [ \"sha256:b21e\" ]\n")
      ConfigFile.load[WithFingerprints](file = configFile, environment = environment) shouldMatch {
        case Left(error @ ConfigError.InvalidFingerprint("certificates[0]", FingerprintError.MalformedDigest)) =>
          error.message shouldContain "64 hex digits"
      }
    }
  }

  test("a fingerprint field holding a number fails with its path") {
    withDirectory { directory =>
      val configFile = Files.writeString(directory.resolve("config.yml"), "certificates: [ 12 ]\n")
      ConfigFile.load[WithFingerprints](file = configFile, environment = environment) shouldBe
        Left(ConfigError.WrongType(key = "certificates[0]", expected = "a string"))
    }
  }

  test("a configuration type seen only as a type parameter is a defect, not a quiet success") {
    withDirectory { directory =>
      val configFile = Files.writeString(directory.resolve("config.yml"), "port: 1\nextra: 2\n")
      intercept[IllegalArgumentException] {
        loadThroughGenericMethod[WithDefault](file = configFile)
      }.getMessage shouldContain "case class"
    }
  }

  test("a configuration type that is not a case class is a defect") {
    withDirectory { directory =>
      val configFile = Files.writeString(directory.resolve("config.yml"), "just text\n")
      intercept[IllegalArgumentException] {
        ConfigFile.load[String](file = configFile, environment = environment)
      }.getMessage shouldContain "case class"
    }
  }

  test("a malformed fingerprint in a list fails with the path of its key") {
    withDirectory { directory =>
      val yaml =
        s"""clients:
           |  - name: laptop
           |    certificates: [ "sha256:${"ab" * 32}" ]
           |  - name: phone
           |    certificates: [ "sha256:b21e" ]
           |""".stripMargin
      val configFile = Files.writeString(directory.resolve("config.yml"), yaml)
      val result     = ConfigFile.load[PinnedClients](file = configFile, environment = environment)
      result shouldBe Left(
        ConfigError.InvalidFingerprint(key = "clients[1].certificates[0]", error = FingerprintError.MalformedDigest)
      )
      result.left.map(_.message) shouldMatch {
        case Left(message) => message shouldContain "'clients[1].certificates[0]'"
      }
    }
  }

  final private case class SecretLoad(file: Path, loaded: Either[ConfigError, Sensitive[String]])

  private def gatewayPassword(mode: String): SecretLoad =
    withDirectory { directory =>
      val file   = writeSecret(directory = directory, name = "gateway_password", mode = mode)
      val config = Files.writeString(directory.resolve("relay.yml"), "password_file: gateway_password\n")
      val loaded = ConfigFile.load[GatewayPasswordFile](file = config, environment = environment).map(_.password_file)
      SecretLoad(file = file, loaded = loaded)
    }

  private def identityPasswordFile(mode: String): SecretLoad =
    withDirectory { directory =>
      val file   = writeSecret(directory = directory, name = "agent.p12.pass", mode = mode)
      val loaded = loadYaml(directory = directory, yaml = validYaml).map(_.identity.password_file)
      SecretLoad(file = file, loaded = loaded)
    }

  private val OwnerOnly = PosixFilePermissions.fromString("rw-------")

  private def writeOwnerOnly(directory: Path, name: String, text: String): Unit =
    val file = directory.resolve(name)
    val _    = Files.writeString(file, text)
    Files.setPosixFilePermissions(file, OwnerOnly): Unit

  private def writeSecret(directory: Path, name: String, mode: String): Path =
    val file = directory.resolve(name)
    val _    = Files.writeString(file, s"$identityPassword\n")
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(mode)): Unit
    file.toAbsolutePath.normalize()

  private def refuseGatewayPassword(mode: String): Unit =
    refuseSecret(key = "password_file", load = gatewayPassword(mode = mode))

  private def refuseSecret(key: String, load: SecretLoad): Unit =
    load.loaded shouldBe Left(
      ConfigError.SecretUnavailable(key = key, error = SecretError.GroupOrOther(file = load.file))
    )
    load.loaded.left.foreach { error =>
      error.message shouldContain load.file.toString
      error.message shouldNotContain identityPassword
    }

  test("a missing configuration file fails as unreadable") {
    withDirectory { directory =>
      val missing = directory.resolve("absent.yml")
      ConfigFile.load[TestConfig](file = missing, environment = environment) shouldMatch {
        case Left(ConfigError.Unreadable(file, _)) => file shouldBe missing
      }
    }
  }
