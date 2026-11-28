package com.worxbend.obsctl.relay.adapter

import com.worxbend.obsctl.kernel.{CertificateFingerprint, Sensitive}
import wvlet.uni.weaver.Weaver

// The shape of `relay.yml`: field names are its keys, and a default value is the default of SPEC 4.5. Every list is a
// `Seq`, because the loader checks the elements of a `Seq` but not of a `Set`. Defaults are how the loader learns that
// a key may be absent, which overrides the house rule against default arguments.

final case class RelayConfigFile(
  listen:               ListenSection = ListenSection(),
  password_file:        Sensitive[String],
  gateway_certificates: Seq[CertificateFingerprint],
  agent:                AgentSection,
  clients:              Seq[ClientSection],
  allowed_addresses:    Seq[String] = Seq.empty,
  limits:               LimitsSection = LimitsSection(),
  lockout:              LockoutSection = LockoutSection(),
) derives Weaver

final case class ListenSection(
  host:  String = "127.0.0.1",
  plain: PlainSection = PlainSection(),
  tls:   TlsSection = TlsSection(),
) derives Weaver

final case class PlainSection(port: Int = 8455, enabled: Boolean = true) derives Weaver

final case class TlsSection(port: Int = 8443) derives Weaver

final case class AgentSection(certificates: Seq[CertificateFingerprint]) derives Weaver

final case class ClientSection(name: String, certificates: Seq[CertificateFingerprint]) derives Weaver

final case class LimitsSection(
  max_sessions:            Int = 16,
  max_pending_handshakes:  Int = 32,
  max_message_bytes:       Int = 4194304,
  identify_timeout_ms:     Int = 5000,
  session_open_timeout_ms: Int = 2000,
  ping_interval_ms:        Int = 5000,
  write_timeout_ms:        Int = 5000,
  shutdown_timeout_ms:     Int = 5000,
) derives Weaver

final case class LockoutSection(failures: Int = 5, window_s: Int = 60, duration_s: Int = 60) derives Weaver
