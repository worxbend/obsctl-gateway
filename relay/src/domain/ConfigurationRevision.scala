package com.worxbend.obsctl.relay.domain

import com.worxbend.obsctl.kernel.CertificateFingerprint
import com.worxbend.obsctl.protocol.obs.PasswordVerifier

/** What applying `proposed` on top of `previous` changes. Restart-only keys keep `previous` (SPEC 4.5). `password` is
  * the verifier the running snapshot keeps: the new one only when the password file itself changed.
  */
final case class ConfigurationRevision(
  applied:                    RelayConfig,
  restartKeys:                Seq[String],
  removedClientFingerprints:  Set[CertificateFingerprint],
  removedAgentFingerprints:   Set[CertificateFingerprint],
  plainDoorStopped:           Boolean,
  plainDoorStarted:           Boolean,
  gatewayCertificatesChanged: Boolean,
)

object ConfigurationRevision:
  def between(previous: RelayConfig, proposed: RelayConfig, password: PasswordVerifier): ConfigurationRevision =
    ConfigurationRevision(
      applied                   = keepRunning(previous = previous, proposed = proposed, password = password),
      restartKeys               = restartKeys(previous = previous, proposed = proposed),
      removedClientFingerprints = clientFingerprints(trust = previous.trust) --
        clientFingerprints(trust = proposed.trust),
      removedAgentFingerprints   = previous.trust.agentCertificates.toSet -- proposed.trust.agentCertificates.toSet,
      plainDoorStopped           = previous.listen.plain.isEnabled && !proposed.listen.plain.isEnabled,
      plainDoorStarted           = !previous.listen.plain.isEnabled && proposed.listen.plain.isEnabled,
      gatewayCertificatesChanged =
        previous.trust.gatewayCertificates.toSet != proposed.trust.gatewayCertificates.toSet,
    )

  private def keepRunning(previous: RelayConfig, proposed: RelayConfig, password: PasswordVerifier): RelayConfig =
    proposed.copy(
      listen = ListenConfig(
        host    = previous.listen.host,
        plain   = PlainListener(port = previous.listen.plain.port, isEnabled = proposed.listen.plain.isEnabled),
        tlsPort = previous.listen.tlsPort,
      ),
      password = password,
      limits   = proposed.limits.copy(
        maxMessageBytes = previous.limits.maxMessageBytes,
        pingInterval    = previous.limits.pingInterval,
        writeTimeout    = previous.limits.writeTimeout,
      ),
    )

  private def restartKeys(previous: RelayConfig, proposed: RelayConfig): Seq[String] =
    Seq(
      ("listen.host", previous.listen.host != proposed.listen.host),
      ("listen.plain.port", previous.listen.plain.port != proposed.listen.plain.port),
      ("listen.tls.port", previous.listen.tlsPort != proposed.listen.tlsPort),
      ("limits.max_message_bytes", previous.limits.maxMessageBytes != proposed.limits.maxMessageBytes),
      ("limits.ping_interval_ms", previous.limits.pingInterval != proposed.limits.pingInterval),
      ("limits.write_timeout_ms", previous.limits.writeTimeout != proposed.limits.writeTimeout),
    ).collect { case (key, changed) if changed => key }

  private def clientFingerprints(trust: TrustTable): Set[CertificateFingerprint] =
    trust.clients.flatMap(_.certificates).toSet
