package com.worxbend.obsctl.relay

import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.relay.adapter.RelayConfigReader
import com.worxbend.obsctl.relay.domain.RelayConfig
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path}
import java.security.SecureRandom
import java.util.Comparator

/** `relay.yml` files for tests: the example of SPEC 4.5, with full fingerprints and a password file beside it. */
object RelayConfigFixture:
  val Password: String = "correct-horse-battery-staple"

  /** The digests of SPEC 4.5 start this way; the example shortens them with an ellipsis. */
  val GatewayText: String = digest(start = "3f9a")
  val AgentText: String   = digest(start = "77c1")
  val LaptopText: String  = digest(start = "b21e")

  val ExampleYaml: String =
    s"""listen:
       |  host: 127.0.0.1                        # the Compose file sets 0.0.0.0 on the private network
       |  plain: { port: 8455, enabled: true }   # false switches ws:// off
       |  tls:   { port: 8443 }
       |password_file: gateway_password
       |gateway_certificates:                    # the relay's own certificate; sent to the agent as its pin set
       |  - $GatewayText
       |agent:
       |  certificates: [ "$AgentText" ]
       |clients:
       |  - name: laptop
       |    certificates: [ "$LaptopText" ]
       |allowed_addresses: []                    # CIDR list for clients; empty allows every address
       |limits:
       |  max_sessions: 16
       |  max_pending_handshakes: 32
       |  max_message_bytes: 4194304
       |  identify_timeout_ms: 5000
       |  session_open_timeout_ms: 2000
       |  ping_interval_ms: 5000
       |  write_timeout_ms: 5000
       |  shutdown_timeout_ms: 5000
       |lockout: { failures: 5, window_s: 60, duration_s: 60 }
       |""".stripMargin

  /** Only the keys without a default. */
  val MinimalYaml: String =
    s"""password_file: gateway_password
       |gateway_certificates: [ "$GatewayText" ]
       |agent: { certificates: [ "$AgentText" ] }
       |clients: [ { name: laptop, certificates: [ "$LaptopText" ] } ]
       |""".stripMargin

  /** The example with both ports 0, so that the system picks free ones. */
  val LoopbackYaml: String = ExampleYaml.replace("port: 8455", "port: 0").replace("port: 8443", "port: 0")

  def load(yaml: String): RelayConfig =
    withConfigFile(yaml = yaml, password = Password) { file =>
      RelayConfigReader(environment = Map.empty, random = SecureRandom())
        .read(file = file)
        .fold(error => throw IllegalStateException(error.message), identity)
    }

  def fingerprint(text: String): CertificateFingerprint =
    CertificateFingerprint.parse(text = text).fold(error => throw IllegalArgumentException(error.message), identity)

  private val OwnerOnly = PosixFilePermissions.fromString("rw-------")

  /** Writes `relay.yml` and its password file into a fresh directory and passes the configuration file on. */
  def withConfigFile[A](yaml: String, password: String)(body: Path => A): A =
    val directory = Files.createTempDirectory("relay-config")
    try
      val passwordFile = directory.resolve("gateway_password")
      val _            = Files.writeString(passwordFile, s"$password\n")
      Files.setPosixFilePermissions(passwordFile, OwnerOnly): Unit
      body(Files.writeString(directory.resolve("relay.yml"), yaml))
    finally Files.walk(directory).sorted(Comparator.reverseOrder()).forEach(path => Files.delete(path))

  def digest(start: String): String = s"sha256:$start${"0" * (64 - start.length)}"
