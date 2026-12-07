package com.worxbend.obsctl.agent

import com.worxbend.obsctl.agent.domain.{AgentConfig, AgentIdentity, GatewayEndpoint, ObsEndpoint}
import com.worxbend.obsctl.kernel.{CertificateFingerprint, Sensitive}
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.util.Comparator

/** The agent's `config.yml` for tests: the example of SPEC 4.5, with a full fingerprint and the identity password file
  * beside it.
  */
object AgentConfigFixture:
  val IdentityPassword: String         = "pkcs12-secret"
  val ObsPassword: String              = "local-obs-password"
  val ObsPasswordVariable: String      = "OBS_WEBSOCKET_PASSWORD"
  val Environment: Map[String, String] = Map(ObsPasswordVariable -> ObsPassword)

  /** The digest of SPEC 4.5 starts this way; the example shortens it with an ellipsis. */
  val GatewayText: String = digest(start = "3f9a")

  /** The agent's own certificate, as the edge would report it to the relay. */
  val AgentText: String = digest(start = "77c1")

  val ExampleYaml: String =
    s"""gateway:
       |  host: 203.0.113.10
       |  port: 443
       |  certificates: [ "$GatewayText" ]       # first pin set; used until the agent has stored one of its own
       |identity:
       |  file: agent.p12                        # the agent's certificate and private key (PKCS#12)
       |  password_file: agent.p12.pass
       |obs:
       |  url: ws://127.0.0.1:4455
       |  password_env: $ObsPasswordVariable
       |""".stripMargin

  /** A snapshot that reaches OBS at `obsUrl`; the gateway and identity parts are carried only. Each call gets its own
    * directory so a pin watcher does not share `trust.yml` with another test.
    */
  def config(obsUrl: String): AgentConfig =
    AgentConfig(
      gateway   = GatewayEndpoint(host = "127.0.0.1", port = 443, certificates = Set(fingerprint(text = GatewayText))),
      identity  = AgentIdentity(file = Path.of("agent.p12"), password = Sensitive(IdentityPassword)),
      obs       = ObsEndpoint(url = obsUrl, password = Sensitive(ObsPassword)),
      directory = Files.createTempDirectory("agent-pins"),
    )

  def fingerprint(text: String): CertificateFingerprint =
    CertificateFingerprint.parse(text = text).fold(error => throw IllegalArgumentException(error.message), identity)

  private val OwnerOnly = PosixFilePermissions.fromString("rw-------")

  /** Writes `config.yml` and the identity password file into a fresh directory and passes the configuration file on. */
  def withConfigFile[A](yaml: String)(body: Path => A): A =
    val directory = Files.createTempDirectory("agent-config")
    try
      val passwordFile = directory.resolve("agent.p12.pass")
      val _            = Files.writeString(passwordFile, s"$IdentityPassword\n")
      Files.setPosixFilePermissions(passwordFile, OwnerOnly): Unit
      body(Files.writeString(directory.resolve("config.yml"), yaml))
    finally Files.walk(directory).sorted(Comparator.reverseOrder()).forEach(path => Files.delete(path))

  def digest(start: String): String = s"sha256:$start${"0" * (64 - start.length)}"
