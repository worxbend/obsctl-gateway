package com.worxbend.obsctl.relay.application

import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.relay.domain.{
  AddressBlock,
  ListenConfig,
  LockoutPolicy,
  RelayConfigSource,
  RelayLimits,
  TrustTable,
}

/** What the current configuration applies, one line per setting, named by its key in `relay.yml`. Shows no secret. */
final class DescribeConfiguration(configuration: RelayConfigSource):
  def summary: Seq[String] =
    val config = configuration.current
    listenLines(listen = config.listen) ++ Seq("password_file: loaded (not shown)") ++
      trustLines(trust = config.trust) ++
      Seq(
        addressesLine(addresses = config.allowedAddresses),
        limitsLine(limits       = config.limits),
        lockoutLine(lockout     = config.lockout),
      )

  private def trustLines(trust: TrustTable): Seq[String] =
    Seq(
      s"gateway_certificates: ${fingerprints(trust.gatewayCertificates)}",
      s"agent.certificates: ${fingerprints(trust.agentCertificates)}",
    ) ++ trust.clients.map(client => s"client '${client.name}': ${fingerprints(client.certificates)}")

  private def addressesLine(addresses: Seq[AddressBlock]): String =
    if addresses.isEmpty then "allowed_addresses: every address"
    else addresses.map(_.text).mkString("allowed_addresses: ", ", ", "")

  private def listenLines(listen: ListenConfig): Seq[String] = Seq(
    s"listen.host: ${listen.host}",
    s"listen.plain: port ${listen.plain.port}, ${if listen.plain.isEnabled then "enabled" else "disabled"}",
    s"listen.tls: port ${listen.tlsPort}",
  )

  private def limitsLine(limits: RelayLimits): String =
    Seq(
      s"max_sessions=${limits.maxSessions}",
      s"max_pending_handshakes=${limits.maxPendingHandshakes}",
      s"max_message_bytes=${limits.maxMessageBytes}",
      s"identify_timeout_ms=${limits.identifyTimeout.toMillis}",
      s"session_open_timeout_ms=${limits.sessionOpenTimeout.toMillis}",
      s"ping_interval_ms=${limits.pingInterval.toMillis}",
      s"write_timeout_ms=${limits.writeTimeout.toMillis}",
      s"shutdown_timeout_ms=${limits.shutdownTimeout.toMillis}",
    ).mkString("limits: ", ", ", "")

  private def lockoutLine(lockout: LockoutPolicy): String =
    s"lockout: failures=${lockout.failures}, window_s=${lockout.window.toSeconds}, " +
      s"duration_s=${lockout.duration.toSeconds}"

  private def fingerprints(list: Seq[CertificateFingerprint]): String =
    if list.isEmpty then "none" else list.map(_.canonical).mkString(", ")
