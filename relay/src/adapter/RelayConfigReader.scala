package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.ConfigFile
import com.worxbend.obsctl.protocol.obs.Salt
import com.worxbend.obsctl.relay.domain.{
  AddressBlock,
  GatewayPassword,
  ListenConfig,
  LockoutPolicy,
  PlainListener,
  RelayConfig,
  RelayConfigError,
  RelayLimits,
  TrustedClient,
  TrustTable,
}
import java.nio.file.Path
import java.security.SecureRandom
import java.time.Duration

/** Reads `relay.yml` and the password file into a validated snapshot; each call makes a new salt. */
final class RelayConfigReader(environment: Map[String, String], random: SecureRandom):
  import ValueRange.{nonBlank, port, positive, positiveMillis}

  def read(file: Path): Either[RelayConfigError, RelayConfig] =
    ConfigFile
      .load[RelayConfigFile](file = file, environment = environment)
      .left
      .map(error => RelayConfigError.Unloadable(error = error))
      .flatMap(loaded => toSnapshot(file = loaded))

  private def toSnapshot(file: RelayConfigFile): Either[RelayConfigError, RelayConfig] =
    for
      listen    <- listenConfig(section = file.listen)
      password  <- GatewayPassword.verifier(password = file.password_file, salt = Salt.random(random = random))
      trust     <- trustTable(file = file)
      addresses <- addressBlocks(texts = file.allowed_addresses)
      limits    <- relayLimits(section = file.limits)
      lockout   <- lockoutPolicy(section = file.lockout)
    yield RelayConfig(
      listen           = listen,
      password         = password,
      trust            = trust,
      allowedAddresses = addresses,
      limits           = limits,
      lockout          = lockout,
    )

  private def listenConfig(section: ListenSection): Either[RelayConfigError, ListenConfig] =
    for
      host      <- nonBlank(key = "listen.host", value = section.host)
      plainPort <- port(key = "listen.plain.port", value = section.plain.port)
      tlsPort   <- port(key = "listen.tls.port", value = section.tls.port)
    yield ListenConfig(
      host    = host,
      plain   = PlainListener(port = plainPort, isEnabled = section.plain.enabled),
      tlsPort = tlsPort,
    )

  private def trustTable(file: RelayConfigFile): Either[RelayConfigError, TrustTable] =
    TrustTable.from(
      gateway = file.gateway_certificates,
      agent   = file.agent.certificates,
      clients = file.clients.map(client => TrustedClient(name = client.name, certificates = client.certificates)),
    )

  private def addressBlocks(texts: Seq[String]): Either[RelayConfigError, Seq[AddressBlock]] =
    val parsed = texts.zipWithIndex.map { (text, index) =>
      AddressBlock
        .parse(text = text)
        .toRight(RelayConfigError.InvalidAddressBlock(key = s"allowed_addresses[$index]", text = text))
    }
    parsed.collectFirst { case Left(error) => error }.toLeft(parsed.collect { case Right(block) => block })

  private def relayLimits(section: LimitsSection): Either[RelayConfigError, RelayLimits] =
    for
      maxSessions          <- positive(key = "limits.max_sessions", value = section.max_sessions)
      maxPendingHandshakes <- positive(key = "limits.max_pending_handshakes", value = section.max_pending_handshakes)
      maxMessageBytes      <- positive(key = "limits.max_message_bytes", value = section.max_message_bytes)
      identifyTimeout      <- positiveMillis(key = "limits.identify_timeout_ms", value = section.identify_timeout_ms)
      sessionOpenTimeout   <-
        positiveMillis(key = "limits.session_open_timeout_ms", value = section.session_open_timeout_ms)
      pingInterval    <- positiveMillis(key = "limits.ping_interval_ms", value = section.ping_interval_ms)
      writeTimeout    <- positiveMillis(key = "limits.write_timeout_ms", value = section.write_timeout_ms)
      shutdownTimeout <- positiveMillis(key = "limits.shutdown_timeout_ms", value = section.shutdown_timeout_ms)
    yield RelayLimits(
      maxSessions          = maxSessions,
      maxPendingHandshakes = maxPendingHandshakes,
      maxMessageBytes      = maxMessageBytes,
      identifyTimeout      = identifyTimeout,
      sessionOpenTimeout   = sessionOpenTimeout,
      pingInterval         = pingInterval,
      writeTimeout         = writeTimeout,
      shutdownTimeout      = shutdownTimeout,
    )

  private def lockoutPolicy(section: LockoutSection): Either[RelayConfigError, LockoutPolicy] =
    for
      failures <- positive(key = "lockout.failures", value = section.failures)
      window   <- positive(key = "lockout.window_s", value = section.window_s)
      duration <- positive(key = "lockout.duration_s", value = section.duration_s)
    yield LockoutPolicy(
      failures = failures,
      window   = Duration.ofSeconds(window),
      duration = Duration.ofSeconds(duration),
    )

private object ValueRange:
  // Port 0 asks the system for a free port, which the tests use.
  private val MaxPort = 65535

  def port(key: String, value: Int): Either[RelayConfigError, Int] =
    Either.cond(
      value >= 0 && value <= MaxPort,
      value,
      RelayConfigError.OutOfRange(key = key, value = value, range = s"between 0 and $MaxPort"),
    )

  def positive(key: String, value: Int): Either[RelayConfigError, Int] =
    Either.cond(value >= 1, value, RelayConfigError.OutOfRange(key = key, value = value, range = "at least 1"))

  def nonBlank(key: String, value: String): Either[RelayConfigError, String] =
    Either.cond(!value.isBlank, value, RelayConfigError.BlankValue(key = key))

  def positiveMillis(key: String, value: Int): Either[RelayConfigError, Duration] =
    positive(key = key, value = value).map(millis => Duration.ofMillis(millis))
