package com.worxbend.obsctl.agent.domain

import com.worxbend.obsctl.kernel.{CertificateFingerprint, Sensitive}
import java.nio.file.Path

/** One validated snapshot of the agent's `config.yml` (SPEC 4.5). */
final case class AgentConfig(gateway: GatewayEndpoint, identity: AgentIdentity, obs: ObsEndpoint)

/** The relay's TLS door, and the pin set that seeds `trust.yml`; the TLS dialer of T3.6 uses them. */
final case class GatewayEndpoint(host: String, port: Int, certificates: Set[CertificateFingerprint])

/** The agent's certificate and private key (PKCS#12), presented by the TLS dialer of T3.6. */
final case class AgentIdentity(file: Path, password: Sensitive[String])

/** The local OBS and its password, which never leaves this host (SPEC 5). */
final case class ObsEndpoint(url: String, password: Sensitive[String])
